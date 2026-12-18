package com.tagokoder.identity.infra.in.grpc;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import com.tagokoder.identity.domain.port.out.IdentityLinkRepositoryPort;
import com.tagokoder.identity.domain.port.out.IdentityRepositoryPort;
import com.tagokoder.identity.infra.security.grpc.GrpcAuth;

import bank.identity.v1.PrincipalServiceGrpc;
import bank.identity.v1.ResolvePrincipalRequest;
import bank.identity.v1.ResolvePrincipalResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import net.devh.boot.grpc.server.service.GrpcService;

@GrpcService
public class PrincipalGrpcService extends PrincipalServiceGrpc.PrincipalServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(PrincipalGrpcService.class);

    private final JwtDecoder jwtDecoder;
    private final IdentityRepositoryPort identities;
    private final IdentityLinkRepositoryPort identityLinks;
    private final String oidcProvider;

    public PrincipalGrpcService(
            JwtDecoder jwtDecoder,
            IdentityRepositoryPort identities,
            IdentityLinkRepositoryPort identityLinks,
            @Value("${identity.oidc.provider:}") String oidcProvider) {
        this.jwtDecoder = jwtDecoder;
        this.identities = identities;
        this.identityLinks = identityLinks;
        if (oidcProvider == null || oidcProvider.isBlank()) {
            throw new IllegalStateException("identity.oidc.provider must be configured");
        }
        this.oidcProvider = oidcProvider.trim().toLowerCase(java.util.Locale.ROOT);
        if (!this.oidcProvider.equals("keycloak") && !this.oidcProvider.equals("cognito")) {
            throw new IllegalStateException("Unsupported identity.oidc.provider");
        }
    }

    @Override
    public void resolvePrincipal(
            ResolvePrincipalRequest request,
            StreamObserver<ResolvePrincipalResponse> responseObserver) {
        try {
            String accessToken = GrpcAuth.extractBearerOrThrow();
            Jwt jwt = jwtDecoder.decode(accessToken);
            String sub = jwt.getSubject();
            if (sub == null || sub.isBlank()) {
                throw Status.UNAUTHENTICATED.withDescription("INVALID_SUBJECT").asRuntimeException();
            }

            var identity = identities.findBySubjectAndProvider(sub, oidcProvider);
            if (identity.isEmpty()) {
                log.warn("RESOLVE_PRINCIPAL_DENY reason=identity_not_found provider={}", oidcProvider);
                throw Status.NOT_FOUND.withDescription("IDENTITY_NOT_FOUND").asRuntimeException();
            }

            String userStatus = identity.get().getUserStatus().name();
            if (!"ACTIVE".equalsIgnoreCase(userStatus)) {
                log.warn("RESOLVE_PRINCIPAL_DENY reason=user_inactive provider={}", oidcProvider);
                throw Status.PERMISSION_DENIED.withDescription("IDENTITY_INACTIVE").asRuntimeException();
            }

            String customerId = identityLinks
                    .findCustomerIdByIdentityId(identity.get().getId())
                    .orElse("");
            if (request.getRequireCustomerLink() && customerId.isBlank()) {
                log.warn("RESOLVE_PRINCIPAL_DENY reason=customer_link_not_found provider={}", oidcProvider);
                throw Status.NOT_FOUND.withDescription("CUSTOMER_LINK_NOT_FOUND").asRuntimeException();
            }

            List<String> roles = jwt.getClaimAsStringList("groups");
            if (roles == null) roles = jwt.getClaimAsStringList("cognito:groups");
            if (roles == null) roles = List.of();

            String issuer = jwt.getIssuer() == null ? "" : jwt.getIssuer().toString();
            String issuerId = issuer.substring(issuer.lastIndexOf('/') + 1);
            String principalId = issuerId + "|" + sub;

            ResolvePrincipalResponse response = ResolvePrincipalResponse.newBuilder()
                    .setSubjectIdOidc(sub)
                    .setPrincipalId(principalId)
                    .setCustomerId(customerId)
                    .addAllRoles(roles)
                    .setUserStatus(userStatus)
                    .build();

            responseObserver.onNext(response);
            responseObserver.onCompleted();

        } catch (StatusRuntimeException e) {
            responseObserver.onError(e);
        } catch (JwtException e) {
            log.warn("RESOLVE_PRINCIPAL_DENY reason=invalid_jwt");
            responseObserver.onError(Status.UNAUTHENTICATED
                    .withDescription("INVALID_TOKEN").asRuntimeException());
        } catch (Exception e) {
            log.error("ResolvePrincipal internal error", e);
            responseObserver.onError(Status.INTERNAL
                    .withDescription("INTERNAL").asRuntimeException());
        }
    }
}
