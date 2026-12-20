package com.tagokoder.account.infra.security.grpc;
import com.tagokoder.account.infra.security.VerifiedTokenClaims;

import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import bank.accounts.v1.ResolveAccountOwnershipRequest;
import bank.accounts.v1.ReserveHoldRequest;
import com.tagokoder.account.application.service.PaymentTransferStore;
import com.tagokoder.account.infra.in.grpc.validation.InternalAccountsGrpcValidators;

import com.tagokoder.account.domain.port.out.IdentityPrincipalPort;
import com.tagokoder.account.infra.security.authz.AccountResourceTemplates;
import com.tagokoder.account.infra.security.authz.AuthzMode;
import com.tagokoder.account.infra.security.authz.RouteAuthzRegistry;
import com.tagokoder.account.infra.security.cedar.CedarPdpClient;
import com.tagokoder.account.infra.security.context.AuthCtx;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import software.amazon.awssdk.services.verifiedpermissions.model.AttributeValue;
import software.amazon.awssdk.services.verifiedpermissions.model.EntityItem;

/** Local authorization: NEVER falls back to allow when a repository or PDP is unavailable. */
public final class LocalCedarAuthzServerInterceptor implements ServerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(LocalCedarAuthzServerInterceptor.class);
    private static final String IDENTITY_CLIENT_ID = "imaginary-bank-identity-service";
    private static final String LEDGER_CLIENT_ID = "imaginary-bank-ledger-service";
    private static final String OWNERSHIP_ROUTE = RouteAuthzRegistry.RESOLVE_ACCOUNT_OWNERSHIP_ROUTE;
    private static final String OWNERSHIP_ACTION = "accounts:ownership_resolve";
    private static final String VALIDATE_ROUTE = "bank.accounts.v1.InternalAccountsService/ValidateAccountsAndLimits";
    private static final String CUSTOMER_CREATE_ROUTE = "bank.accounts.v1.CustomersService/CreateCustomer";
    private static final String OPEN_BONUS_ROUTE = "bank.accounts.v1.InternalAccountsService/OpenAccountWithOpeningBonus";
    private static final Metadata.Key<String> AUTH = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private final RouteAuthzRegistry registry;
    private final JwtDecoder decoder;
    private final IdentityPrincipalPort identities;
    private final AccountResourceTemplates templates;
    private final CedarPdpClient cedar;

    public LocalCedarAuthzServerInterceptor(RouteAuthzRegistry registry, JwtDecoder decoder,
            IdentityPrincipalPort identities, AccountResourceTemplates templates, CedarPdpClient cedar) {
        this.registry = registry;
        this.decoder = decoder;
        this.identities = identities;
        this.templates = templates;
        this.cedar = cedar;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        final String route = call.getMethodDescriptor().getFullMethodName();
        if (route.startsWith("grpc.health.v1.Health/")) return next.startCall(call, headers);
        // Do not expose reflection anonymously on shared or non-local networks.
        var def = registry.get(route);
        if (def == null) {
            log.warn(
                "AUTHZ_DENY reason=route_not_registered route={}",
                route
            );
            return reject(call, Status.PERMISSION_DENIED);
        }
        if (def.mode() == AuthzMode.PUBLIC && !def.critical()) return next.startCall(call, headers);
        if (def.mode() == AuthzMode.PUBLIC) return reject(call, Status.PERMISSION_DENIED);

        String bearer = headers.get(AUTH);
        if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7) || bearer.length() <= 7)
            return reject(call, Status.UNAUTHENTICATED);
        String token = bearer.substring(7).trim();
        final Jwt jwt;
        try {
            jwt = decoder.decode(token);
            if (jwt.getSubject() == null || jwt.getSubject().isBlank())
                return reject(call, Status.UNAUTHENTICATED);
        } catch (Exception ex) { return reject(call, Status.UNAUTHENTICATED); }

        // These two provisioning operations require a dedicated confidential Keycloak
        // client. An end-user JWT must NEVER invoke them.
        if (CUSTOMER_CREATE_ROUTE.equals(route) || OPEN_BONUS_ROUTE.equals(route)) {
            if (!isIdentityService(jwt)) {
                log.warn("AUTHZ_DENY reason=wrong_service_identity route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }
            return authorizeIdentityService(call, headers, next, route, def, jwt);
        }

        if ("bank.accounts.v1.InternalAccountsService/ReserveHold".equals(route)) {
            if (!"true".equals(System.getenv("PAYMENT_EXECUTION_ENABLED")) || !isLedgerService(jwt) || !"Bearer".equals(jwt.getClaimAsString("typ")) || !def.critical() || def.mode() != AuthzMode.AUTHZ
                || !"accounts:hold_reserve".equals(def.actionId())) return reject(call, Status.PERMISSION_DENIED);
            return authorizeLedgerTransferReserve(call, headers, next, route, jwt);
        }
        if ("bank.accounts.v1.InternalAccountsService/ReleaseHold".equals(route)) return reject(call, Status.PERMISSION_DENIED);

        if (VALIDATE_ROUTE.equals(route) && isLedgerService(jwt)) {
            return authorizeLedgerBonusValidation(call, headers, next, route, def, jwt);
        }

        // New v0.8.0 internal endpoint: only Ledger's authenticated service account.
        // Keep this path separate from the registration-bonus validation and users.
        if (OWNERSHIP_ROUTE.equals(route)) {
            boolean serviceIdentityValid = isLedgerService(jwt);
            log.info("AUTHZ_M2M stage=identity_check route={} isLedgerService={}",
                route, serviceIdentityValid);
            if (!serviceIdentityValid) {
                log.warn("AUTHZ_DENY reason=invalid_ledger_service_identity route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }
            return authorizeLedgerOwnershipLookup(call, headers, next, route, def, jwt);
        }


        // All other operations retain the existing end-user authorization flow.
        // An Identity M2M token must never accidentally enter a user-only branch.
        if (!VerifiedTokenClaims.isKeycloakUser(jwt)) {
            log.warn("AUTHZ_DENY reason=wrong_user_client route={}", route);
            return reject(call, Status.PERMISSION_DENIED);
        }

        // ResolvePrincipal is a server-side identity-to-customer binding, never trust customer_id from JWT.
        final IdentityPrincipalPort.PrincipalInfo verified;

        try {
            long principalStart = System.nanoTime();
            verified = identities.resolvePrincipal(
                token,
                def.requireCustomerLink(),
                def.actionId()
            );
            log.info(
                "AUTHZ_TIMING stage=resolve_principal route={} elapsedMs={}",
                route,
                (System.nanoTime() - principalStart) / 1_000_000
            );

            if (verified == null) {
                log.warn("AUTHZ_DENY reason=principal_null route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }

            if (!jwt.getSubject().equals(verified.subjectIdOidc())) {
                log.warn("AUTHZ_DENY reason=subject_mismatch route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }

            if (!"ACTIVE".equalsIgnoreCase(verified.userStatus())) {
                log.warn("AUTHZ_DENY reason=user_inactive route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }

            if (def.requireCustomerLink() &&
                (verified.customerId() == null ||
                verified.customerId().isBlank())) {

                log.warn("AUTHZ_DENY reason=customer_link_missing route={}", route);
                return reject(call, Status.PERMISSION_DENIED);
            }

        } catch (io.grpc.StatusRuntimeException ex) {
            log.warn(
                    "AUTHZ_DENY reason=resolve_principal_grpc " +
                    "route={} grpcCode={} grpcDescription={}",
                    route,
                    ex.getStatus().getCode(),
                    ex.getStatus().getDescription()
                );

                return reject(call, Status.PERMISSION_DENIED);

        } catch (Exception ex) {
            log.warn(
                "AUTHZ_DENY reason=resolve_principal_exception route={} errorType={}",
                route,
                ex.getClass().getSimpleName()
            );

            return reject(call, Status.PERMISSION_DENIED);
        }

        String customerId = verified.customerId() == null ? "" : verified.customerId();
        List<String> roles = verified.roles() == null ? List.of() : verified.roles();
        boolean mfa = VerifiedTokenClaims.verifiedMfa(jwt.getClaims().get("amr"));
        // The service must establish MFA from trusted IdP claims; absent evidence means false.
        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), customerId, roles, mfa);
        Context secured = Context.current().withValue(AuthCtx.PRINCIPAL, principal);
        if (def.mode() == AuthzMode.AUTHN_ONLY)
            return Contexts.interceptCall(secured, call, headers, next);
        if (def.mode() != AuthzMode.AUTHZ) return reject(call, Status.PERMISSION_DENIED);

        AtomicBoolean closed = new AtomicBoolean(false);
        ServerCall<ReqT, RespT> guarded = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override public void close(Status status, Metadata trailers) {
                if (closed.compareAndSet(false, true)) super.close(status, trailers);
            }
        };
        ServerCall.Listener<ReqT> delegate = Contexts.interceptCall(secured, guarded, headers, next);
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
            private boolean authorized = false;
            @Override public void onMessage(ReqT message) {
                if (closed.get() || authorized) { guarded.close(Status.PERMISSION_DENIED, new Metadata()); return; }
                try {
                    var p = new AccountResourceTemplates.PrincipalData(
                        verified.principalId(), customerId, roles, mfa);
                    var resource = templates.resolve(def.resourceTemplate(), route, message, p);
                    EntityItem entity = resource.resourceEntity();
                    if (entity == null || entity.identifier() == null) throw new IllegalStateException("missing resource");
                    String resourceType = entity.identifier().entityType();
                    String resourceId = entity.identifier().entityId();
                    boolean recipientLookup = RouteAuthzRegistry.RECIPIENT_LOOKUP_ROUTE.equals(route);
                    if (recipientLookup) {
                        if (!"accounts:lookup".equals(def.actionId()) ||
                            !"ImaginaryBank::RecipientLookup".equals(resourceType) ||
                            !"internal-transfer".equals(resourceId)) {
                            throw new IllegalStateException("invalid lookup resource");
                        }
                    } else if (!List.of("ImaginaryBank::Account", "ImaginaryBank::Customer").contains(resourceType)) {
                        throw new IllegalStateException("unsupported resource");
                    }
                    Map<String,Object> attrs = cedarAttrs(entity.attributes());
                    if (resourceType.equals("ImaginaryBank::Account") && !attrs.containsKey("owner_customer_id"))
                        throw new IllegalStateException("missing account owner");
                    if (resourceType.equals("ImaginaryBank::Customer") && !attrs.containsKey("customer_id"))
                        throw new IllegalStateException("missing customer id");
                    String principalId = verified.principalId();
                    if (principalId == null || principalId.isBlank() || customerId.isBlank())
                        throw new IllegalStateException("unlinked principal");
                    Map<String,Object> userAttrs = Map.of("customer_id", customerId, "active", true);
                    Map<String,Object> entities = Map.of("entities", List.of(
                        Map.of("uid", Map.of("type", "ImaginaryBank::User", "id", principalId),
                            "attrs", userAttrs, "parents", List.of()),
                        Map.of("uid", Map.of("type", resourceType, "id", resourceId),
                            "attrs", attrs, "parents", List.of())
                    ));
                    Map<String,Object> context = new HashMap<>();
                    context.put("mfa_verified", mfa);
                    long cedarStart = System.nanoTime();
                    boolean allow = cedar.isAllowed(new CedarPdpClient.Request(
                        uid("ImaginaryBank::User", principalId),
                        uid("ImaginaryBank::Action", def.actionId()),
                        uid(resourceType, resourceId), entities, context));
                    log.info(
                        "AUTHZ_TIMING stage=cedar route={} elapsedMs={} allow={}",
                        route,
                        (System.nanoTime() - cedarStart) / 1_000_000,
                        allow
                    );
                    if (!allow) { guarded.close(Status.PERMISSION_DENIED.withDescription("Policy denied"), new Metadata()); return; }
                    authorized = true;
                    super.onMessage(message);
                } catch (Exception ex) {
                    guarded.close(Status.PERMISSION_DENIED.withDescription("Authorization failed"), new Metadata());
                }
            }
            @Override public void onHalfClose() {
                if (!closed.get() && authorized) super.onHalfClose();
                else if (!closed.get()) guarded.close(Status.PERMISSION_DENIED, new Metadata());
            }
        };
    }

    /**
     * Client-credentials tokens issued by Keycloak have an authorized party
     * and a service-account username. Both are checked against the exact,
     * server-configured service client ID; JWT signature, issuer and audience
     * were already validated by JwtDecoder.
     */
    private <ReqT, RespT> ServerCall.Listener<ReqT> authorizeLedgerTransferReserve(
            ServerCall<ReqT,RespT> call, Metadata headers, ServerCallHandler<ReqT,RespT> next, String route, Jwt jwt) {
        AtomicBoolean closed = new AtomicBoolean(false);
        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), "", List.of(), false);
        Context secured = Context.current().withValue(AuthCtx.PRINCIPAL, principal).withValue(AuthCtx.LEDGER_TRANSFER_RESERVE, true);
        var guarded = new ForwardingServerCall.SimpleForwardingServerCall<ReqT,RespT>(call) {
            @Override public void close(Status status, Metadata trailers) {
                if (closed.compareAndSet(false,true)) super.close(status,trailers);
            }
        };
        var delegate = Contexts.interceptCall(secured, guarded, headers, next);
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(delegate) {
            private boolean authorized;
            @Override public void onMessage(ReqT message) {
                if (closed.get() || authorized) { guarded.close(Status.PERMISSION_DENIED,new Metadata()); return; }
                try {
                    if (!(message instanceof ReserveHoldRequest request)) throw new IllegalArgumentException();
                    var input = InternalAccountsGrpcValidators.toReserveHoldInput(request);
                    var transfer = PaymentTransferStore.fromReserve(input.accountId(),input.holdId(),input.currency(),input.amount(),input.reasonOrNull(),input.idempotencyKey());
                    String id=transfer.hold().toString();
                    var entities=Map.<String,Object>of("entities",List.of(
                        Map.of("uid",Map.of("type","ImaginaryBank::Service","id",LEDGER_CLIENT_ID),"attrs",Map.of("client_id",LEDGER_CLIENT_ID,"active",true),"parents",List.of()),
                        Map.of("uid",Map.of("type","ImaginaryBank::PaymentHold","id",id),"attrs",Map.of("source_account_id",transfer.source().toString(),"destination_account_id",transfer.destination().toString(),"currency",transfer.currency(),"hold_id",id),"parents",List.of())
                    ));
                    boolean allow=cedar.isAllowed(new CedarPdpClient.Request(uid("ImaginaryBank::Service",LEDGER_CLIENT_ID),
                        uid("ImaginaryBank::Action","accounts:hold_reserve"),uid("ImaginaryBank::PaymentHold",id),entities,Map.of("mfa_verified",false)));
                    log.info("AUTHZ_M2M stage=cedar route={} action=accounts:hold_reserve allow={}",route,allow);
                    if(!allow){guarded.close(Status.PERMISSION_DENIED,new Metadata());return;}
                    authorized=true; super.onMessage(message);
                } catch(Exception ex) { guarded.close(Status.PERMISSION_DENIED,new Metadata()); }
            }
            @Override public void onHalfClose() {
                if (!closed.get() && authorized) super.onHalfClose();
                else if (!closed.get()) guarded.close(Status.PERMISSION_DENIED,new Metadata());
            }
        };
    }

    private static boolean hasScope(Jwt jwt, String required) {
        Object value = jwt.getClaims().get("scope");
        return value instanceof String scopes
            && java.util.Arrays.asList(scopes.split(" +")).contains(required);
    }

    private static boolean isLedgerService(Jwt jwt) {
        return VerifiedTokenClaims.isKeycloakService(jwt, LEDGER_CLIENT_ID) && hasScope(jwt, "account.ledger");
    }

    /**
     * Authorize ONLY the internal ownership lookup used by Ledger before
     * performing BOLA/Cedar checks for account statements. Identity is not
     * consulted for a client-credentials token. Account existence/ownership
     * remains in the application use case and repository adapter.
     */
    private <ReqT, RespT> ServerCall.Listener<ReqT> authorizeLedgerOwnershipLookup(
            ServerCall<ReqT, RespT> call,
            Metadata headers,
            ServerCallHandler<ReqT, RespT> next,
            String route,
            com.tagokoder.account.infra.security.authz.RouteDef def,
            Jwt jwt) {

        if (!OWNERSHIP_ROUTE.equals(route)
                || def.mode() != AuthzMode.AUTHZ
                || def.requireCustomerLink()
                || !OWNERSHIP_ACTION.equals(def.actionId())) {
            log.warn("AUTHZ_DENY reason=ownership_route_definition_invalid route={}", route);
            return reject(call, Status.PERMISSION_DENIED);
        }

        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), "", List.of(), false);
        Context secured = Context.current().withValue(AuthCtx.PRINCIPAL, principal);
        AtomicBoolean closed = new AtomicBoolean(false);

        ServerCall<ReqT, RespT> guarded =
            new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                @Override
                public void close(Status status, Metadata trailers) {
                    if (closed.compareAndSet(false, true)) {
                        super.close(status, trailers);
                    }
                }
            };

        ServerCall.Listener<ReqT> delegate =
            Contexts.interceptCall(secured, guarded, headers, next);

        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
            private boolean authorized;

            @Override
            public void onMessage(ReqT message) {
                if (closed.get()) return;
                if (authorized) {
                    guarded.close(Status.PERMISSION_DENIED, new Metadata());
                    return;
                }

                try {
                    if (!(message instanceof ResolveAccountOwnershipRequest request)) {
                        throw new IllegalArgumentException("unexpected ownership request type");
                    }

                    // UUID is validated before Cedar; canonical value is used
                    // to prevent ambiguous resource identities.
                    UUID accountId = UUID.fromString(request.getAccountId());
                    String canonicalAccountId = accountId.toString();
                    if (!canonicalAccountId.equals(request.getAccountId())) {
                        throw new IllegalArgumentException("non-canonical account ID");
                    }

                    Map<String, Object> entities = Map.of("entities", List.of(
                        Map.of(
                            "uid", Map.of("type", "ImaginaryBank::Service", "id", LEDGER_CLIENT_ID),
                            "attrs", Map.of("client_id", LEDGER_CLIENT_ID, "active", true),
                            "parents", List.of()
                        ),
                        Map.of(
                            "uid", Map.of("type", "ImaginaryBank::OwnershipLookup", "id", canonicalAccountId),
                            "attrs", Map.of("account_id", canonicalAccountId),
                            "parents", List.of()
                        )
                    ));

                    long cedarStart = System.nanoTime();
                    boolean allow = cedar.isAllowed(new CedarPdpClient.Request(
                        uid("ImaginaryBank::Service", LEDGER_CLIENT_ID),
                        uid("ImaginaryBank::Action", OWNERSHIP_ACTION),
                        uid("ImaginaryBank::OwnershipLookup", canonicalAccountId),
                        entities,
                        Map.of("mfa_verified", false)
                    ));
                    log.info(
                        "AUTHZ_M2M stage=cedar route={} action={} elapsedMs={} allow={}",
                        route, OWNERSHIP_ACTION,
                        (System.nanoTime() - cedarStart) / 1_000_000, allow
                    );

                    if (!allow) {
                        log.warn("AUTHZ_DENY reason=cedar_ownership_lookup route={}", route);
                        guarded.close(Status.PERMISSION_DENIED.withDescription("Policy denied"), new Metadata());
                        return;
                    }

                    authorized = true;
                    super.onMessage(message);
                } catch (Exception ex) {
                    // Avoid logging account ID, JWT or raw request contents.
                    log.warn("AUTHZ_DENY reason=ownership_lookup_invalid route={} errorType={}",
                        route, ex.getClass().getSimpleName());
                    guarded.close(Status.PERMISSION_DENIED.withDescription("Authorization failed"), new Metadata());
                }
            }

            @Override
            public void onHalfClose() {
                if (!closed.get() && authorized) super.onHalfClose();
                else if (!closed.get()) guarded.close(Status.PERMISSION_DENIED, new Metadata());
            }
        };
    }

    // This is narrowly scoped to the *self-credit* validation executed by
    // CreditAccountSystem. The Account handler still validates existence and
    // account status. No other Ledger M2M route is exposed.
    private <ReqT, RespT> ServerCall.Listener<ReqT> authorizeLedgerBonusValidation(
            ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next, String route,
            com.tagokoder.account.infra.security.authz.RouteDef def, Jwt jwt) {
        if (def.mode() != AuthzMode.AUTHZ || !VALIDATE_ROUTE.equals(route))
            return reject(call, Status.PERMISSION_DENIED);
        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), "", List.of(), false);
        Context secured = Context.current().withValue(AuthCtx.PRINCIPAL, principal);
        AtomicBoolean closed = new AtomicBoolean(false);
        ServerCall<ReqT, RespT> guarded = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override public void close(Status status, Metadata trailers) {
                if (closed.compareAndSet(false, true)) super.close(status, trailers);
            }
        };
        ServerCall.Listener<ReqT> delegate = Contexts.interceptCall(secured, guarded, headers, next);
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
            private boolean authorized;
            @Override public void onMessage(ReqT message) {
                if (closed.get() || authorized) {
                    guarded.close(Status.PERMISSION_DENIED, new Metadata()); return;
                }
                try {
                    var m = message.getClass();
                    String source = (String) m.getMethod("getSourceAccountId").invoke(message);
                    String dest = (String) m.getMethod("getDestinationAccountId").invoke(message);
                    String currency = (String) m.getMethod("getCurrency").invoke(message);
                    String amount = (String) m.getMethod("getAmount").invoke(message);
                    java.util.UUID accountId = java.util.UUID.fromString(source);
                    if (!source.equals(dest) || !"USD".equals(currency) ||
                            new java.math.BigDecimal(amount).compareTo(new java.math.BigDecimal("50.00")) != 0) {
                        throw new IllegalArgumentException("not a registration bonus self-credit validation");
                    }
                    String id = accountId.toString();
                    Map<String, Object> entities = Map.of("entities", List.of(
                        Map.of("uid", Map.of("type", "ImaginaryBank::Service", "id", LEDGER_CLIENT_ID),
                            "attrs", Map.of("client_id", LEDGER_CLIENT_ID, "active", true), "parents", List.of()),
                        Map.of("uid", Map.of("type", "ImaginaryBank::AccountValidation", "id", id),
                            "attrs", Map.of("account_id", id, "currency", currency, "amount", "50.00"),
                            "parents", List.of())
                    ));
                    long cedarStart = System.nanoTime();
                    boolean allow = cedar.isAllowed(new CedarPdpClient.Request(
                        uid("ImaginaryBank::Service", LEDGER_CLIENT_ID),
                        uid("ImaginaryBank::Action", "accounts:validate_bonus"),
                        uid("ImaginaryBank::AccountValidation", id), entities,
                        Map.of("mfa_verified", false)));
                    log.info(
                        "AUTHZ_TIMING stage=cedar route={} elapsedMs={} allow={}",
                        route,
                        (System.nanoTime() - cedarStart) / 1_000_000,
                        allow
                    );
                    if (!allow) {
                        log.warn("AUTHZ_DENY reason=cedar_ledger_bonus_validation route={}", route);
                        guarded.close(Status.PERMISSION_DENIED.withDescription("Policy denied"), new Metadata());
                        return;
                    }
                    authorized = true;
                    super.onMessage(message);
                } catch (Exception ex) {
                    log.warn("AUTHZ_DENY reason=invalid_ledger_bonus_validation route={} type={}",
                        route, ex.getClass().getSimpleName());
                    guarded.close(Status.PERMISSION_DENIED.withDescription("Authorization failed"), new Metadata());
                }
            }
            @Override public void onHalfClose() {
                if (!closed.get() && authorized) super.onHalfClose();
                else if (!closed.get()) guarded.close(Status.PERMISSION_DENIED, new Metadata());
            }
        };
    }

    private static boolean isIdentityService(Jwt jwt) {
        return VerifiedTokenClaims.isKeycloakService(jwt, IDENTITY_CLIENT_ID) && hasScope(jwt, "account.provision");
    }

    private <ReqT, RespT> ServerCall.Listener<ReqT> authorizeIdentityService(
            ServerCall<ReqT, RespT> call,
            Metadata headers,
            ServerCallHandler<ReqT, RespT> next,
            String route,
            com.tagokoder.account.infra.security.authz.RouteDef def,
            Jwt jwt) {

        if (def.mode() != AuthzMode.AUTHZ || def.requireCustomerLink()) {
            return reject(call, Status.PERMISSION_DENIED);
        }

        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), "", List.of(), false);
        Context secured = Context.current().withValue(AuthCtx.PRINCIPAL, principal);
        AtomicBoolean closed = new AtomicBoolean(false);
        ServerCall<ReqT, RespT> guarded = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override public void close(Status status, Metadata trailers) {
                if (closed.compareAndSet(false, true)) super.close(status, trailers);
            }
        };
        ServerCall.Listener<ReqT> delegate = Contexts.interceptCall(secured, guarded, headers, next);

        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
            private boolean authorized;

            @Override public void onMessage(ReqT message) {
                if (closed.get() || authorized) {
                    guarded.close(Status.PERMISSION_DENIED, new Metadata());
                    return;
                }
                try {
                    var caller = new AccountResourceTemplates.PrincipalData(
                        "svc:identity", "", List.of(), false);
                    var resolved = templates.resolve(def.resourceTemplate(), route, message, caller);
                    EntityItem entity = resolved.resourceEntity();
                    if (entity == null || entity.identifier() == null) {
                        throw new IllegalStateException("missing provisioning resource");
                    }
                    String kind = entity.identifier().entityType();
                    String resourceId = entity.identifier().entityId();
                    Map<String, Object> attrs = cedarAttrs(entity.attributes());
                    if (CUSTOMER_CREATE_ROUTE.equals(route)) {
                        if (!"ImaginaryBank::Customer".equals(kind) ||
                                !attrs.containsKey("customer_id")) {
                            throw new IllegalStateException("invalid customer creation resource");
                        }
                    } else if (OPEN_BONUS_ROUTE.equals(route)) {
                        if (!"ImaginaryBank::Account".equals(kind) ||
                                !attrs.containsKey("owner_customer_id")) {
                            throw new IllegalStateException("invalid opening bonus resource");
                        }
                        // The registration activation reference is established by Identity,
                        // and must be stable across retries. The account service should
                        // independently enforce deduplication as well.
                        var ext = resolved.contextAttrs() == null ? null :
                            resolved.contextAttrs().get("external_ref");
                        String externalRef = ext == null ? null : ext.string();
                        if (externalRef == null || !externalRef.startsWith("act:") ||
                                !externalRef.endsWith(":savings")) {
                            throw new IllegalStateException("invalid opening bonus reference");
                        }
                    } else {
                        throw new IllegalStateException("unexpected service route");
                    }
                    if (resourceId == null || resourceId.isBlank()) {
                        throw new IllegalStateException("empty resource identifier");
                    }

                    Map<String, Object> entities = Map.of("entities", List.of(
                        Map.of("uid", Map.of("type", "ImaginaryBank::Service", "id", IDENTITY_CLIENT_ID),
                            "attrs", Map.of("client_id", IDENTITY_CLIENT_ID, "active", true),
                            "parents", List.of()),
                        Map.of("uid", Map.of("type", kind, "id", resourceId),
                            "attrs", attrs, "parents", List.of())
                    ));
                    // Existing action schemas require mfa_verified in context.
                    Map<String, Object> context = Map.of("mfa_verified", false);
                    long cedarStart = System.nanoTime();
                    boolean allow = cedar.isAllowed(new CedarPdpClient.Request(
                        uid("ImaginaryBank::Service", IDENTITY_CLIENT_ID),
                        uid("ImaginaryBank::Action", def.actionId()),
                        uid(kind, resourceId), entities, context));
                    log.info(
                        "AUTHZ_TIMING stage=cedar route={} elapsedMs={} allow={}",
                        route,
                        (System.nanoTime() - cedarStart) / 1_000_000,
                        allow
                    );
                    if (!allow) {
                        log.warn("AUTHZ_DENY reason=cedar_policy route={} action={}", route, def.actionId());
                        guarded.close(Status.PERMISSION_DENIED.withDescription("Policy denied"), new Metadata());
                        return;
                    }
                    authorized = true;
                    super.onMessage(message);
                } catch (Exception ex) {
                    // Never log the request, token, or personal customer fields.
                    log.warn("AUTHZ_DENY reason=service_resource_invalid route={} errorType={}",
                        route, ex.getClass().getSimpleName());
                    guarded.close(Status.PERMISSION_DENIED.withDescription("Authorization failed"), new Metadata());
                }
            }

            @Override public void onHalfClose() {
                if (!closed.get() && authorized) super.onHalfClose();
                else if (!closed.get()) guarded.close(Status.PERMISSION_DENIED, new Metadata());
            }
        };
    }

    private static String uid(String type, String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("empty entity ID");
        // Use JSON quoting for Cedar entity UID string to avoid injection through identifier.
        String escaped = id.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r");
        return type + "::\"" + escaped + "\"";
    }
    private static Map<String,Object> cedarAttrs(Map<String,AttributeValue> raw) {
        Map<String,Object> out = new HashMap<>();
        if (raw == null) return out;
        for (var entry : raw.entrySet()) {
            AttributeValue v = entry.getValue();
            if (v != null && v.string() != null) out.put(entry.getKey(), v.string());
        }
        return out;
    }
    private static <ReqT,RespT> ServerCall.Listener<ReqT> reject(ServerCall<ReqT,RespT> call, Status status) {
        call.close(status.withDescription("Request rejected"), new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
