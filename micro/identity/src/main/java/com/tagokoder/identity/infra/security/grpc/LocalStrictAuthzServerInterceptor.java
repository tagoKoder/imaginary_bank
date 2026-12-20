package com.tagokoder.identity.infra.security.grpc;
import com.tagokoder.identity.infra.security.VerifiedTokenClaims;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.tagokoder.identity.infra.security.authz.BffServiceAccess;

import com.tagokoder.identity.infra.security.authz.AuthzMode;
import com.tagokoder.identity.infra.security.authz.RouteAuthzRegistry;
import com.tagokoder.identity.infra.security.context.AuthCtx;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/** Local-only bridge: SERVICE_ONLY requires the trusted BFF and scope; AUTHN_ONLY needs a trusted user JWT;
 *  authorization-policy routes are DENIED until Cedar is implemented in Phase 3. */
public final class LocalStrictAuthzServerInterceptor implements ServerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(LocalStrictAuthzServerInterceptor.class);
    private static final Metadata.Key<String> AUTH =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private final RouteAuthzRegistry registry;
    private final JwtDecoder decoder;

    public LocalStrictAuthzServerInterceptor(RouteAuthzRegistry registry, JwtDecoder decoder) {
        this.registry = registry;
        this.decoder = decoder;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getFullMethodName();
        if (method.startsWith("grpc.health.v1.Health/") ||
            method.startsWith("grpc.reflection.v1alpha.ServerReflection/")) {
            return next.startCall(call, headers);
        }
        var def = registry.get(method);
        if (def == null) return deny(call, Status.PERMISSION_DENIED);
        if (def.mode() == AuthzMode.PUBLIC) return deny(call, Status.PERMISSION_DENIED);
        String auth = headers.get(AUTH);
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() <= 7) {
            log.info("AUTHZ_DENY route={} reason=missing_or_invalid_token", method);
            return deny(call, Status.UNAUTHENTICATED);
        }
        Jwt jwt;
        try {
            jwt = decoder.decode(auth.substring(7));
            if (jwt.getSubject() == null || jwt.getSubject().isBlank()) {
                log.info("AUTHZ_DENY route={} reason=missing_or_invalid_token", method);
            return deny(call, Status.UNAUTHENTICATED);
            }
        } catch (Exception ex) {
            log.info("AUTHZ_DENY route={} reason=missing_or_invalid_token", method);
            return deny(call, Status.UNAUTHENTICATED);
        }
        if (def.mode() == AuthzMode.SERVICE_ONLY) {
            if (!BffServiceAccess.allows(jwt, method)) {
                log.warn("AUTHZ_M2M route={} decision=DENY reason=client_audience_or_scope", method);
                return deny(call, Status.PERMISSION_DENIED);
            }
            log.info("AUTHZ_M2M route={} decision=ALLOW client=imaginary-bank-bff-service", method);
            // Never populate an end-user principal from a service credential.
            return next.startCall(call, headers);
        }
        // Local AUTHN_ONLY routes here are end-user routes, including forwarded
        // user tokens for ResolvePrincipal. Service-account tokens are not users.
        if (!VerifiedTokenClaims.isKeycloakUser(jwt)) {
            return deny(call, Status.PERMISSION_DENIED);
        }
        if (def.mode() != AuthzMode.AUTHN_ONLY) {
            return deny(call, Status.PERMISSION_DENIED);
        }
        List<String> roles = jwt.getClaimAsStringList("groups");
        if (roles == null) roles = jwt.getClaimAsStringList("cognito:groups");
        if (roles == null) roles = List.of();
        String customerId = jwt.getClaimAsString("custom:customer_id");
        boolean mfa = VerifiedTokenClaims.verifiedMfa(jwt.getClaims().get("amr"));
        var principal = new AuthCtx.AuthPrincipal(jwt.getSubject(), customerId, roles, mfa);
        Context context = Context.current().withValue(AuthCtx.PRINCIPAL, principal);
        return Contexts.interceptCall(context, call, headers, next);
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> deny(
        ServerCall<ReqT, RespT> call, Status status) {
        call.close(status.withDescription("Request rejected"), new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
