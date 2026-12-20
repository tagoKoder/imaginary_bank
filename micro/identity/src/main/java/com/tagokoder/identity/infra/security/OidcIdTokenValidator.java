package com.tagokoder.identity.infra.security;

import java.time.Instant;
import java.util.List;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import java.util.Locale;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

import com.tagokoder.identity.application.OidcProperties;
import com.tagokoder.identity.infra.out.oidc.OidcDiscoveryClient;

@Component
public class OidcIdTokenValidator {

    private final OidcDiscoveryClient discovery;
    private final OidcProperties props;

    public OidcIdTokenValidator(OidcDiscoveryClient discovery, OidcProperties props) {
        this.discovery = discovery;
        this.props = props;
    }

    public Jwt validate(String idToken, String expectedNonce) {
        if (idToken == null || idToken.isBlank() || expectedNonce == null || expectedNonce.isBlank()) {
            throw invalid("Missing ID token or expected nonce");
        }
        String provider = props.getProvider();
        if (provider == null) {
            throw new IllegalStateException("identity.oidc.provider is required");
        }
        provider = provider.trim().toLowerCase(Locale.ROOT);
        if (!provider.equals("cognito") && !provider.equals("keycloak")) {
            throw new IllegalStateException("Unsupported OIDC provider: " + provider);
        }
        if (props.getClientId() == null || props.getClientId().isBlank()) {
            throw new IllegalStateException("identity.oidc.clientId is required");
        }

        var meta = discovery.getMetadata();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(meta.jwks_uri()).jwsAlgorithm(SignatureAlgorithm.RS256).build();

        OAuth2TokenValidator<Jwt> issuerAndTime = JwtValidators.createDefaultWithIssuer(meta.issuer());
        OAuth2TokenValidator<Jwt> audience = jwt -> {
            var audiences = jwt.getAudience();
            Object azp = jwt.getClaims().get("azp");
            if (audiences != null && audiences.contains(props.getClientId())
                && (!jwt.hasClaim("azp") || props.getClientId().equals(azp))
                && (audiences.size() == 1 || props.getClientId().equals(azp))) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                new OAuth2Error("invalid_token", "ID token audience mismatch", null));
        };
        OAuth2TokenValidator<Jwt> tokenType = jwt -> {
            if (!VerifiedTokenClaims.hasValidLifetimeAndSubject(jwt, Instant.now())) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "ID token lifetime or subject invalid", null));
            }
            if ("cognito".equals(providerForValidation())) {
                if ("id".equals(jwt.getClaimAsString("token_use"))) {
                    return OAuth2TokenValidatorResult.success();
                }
                return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Cognito token_use must be id", null));
            }
            // Keycloak normally does not issue Cognito's token_use claim.
            // Reject an access-token claim if someone presents one as an ID token.
            if (jwt.hasClaim("token_use") || !"ID".equals(jwt.getClaims().get("typ"))) {
                return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Wrong Keycloak ID token profile", null));
            }
            return OAuth2TokenValidatorResult.success();
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuerAndTime, audience, tokenType));
        Jwt jwt = decoder.decode(idToken);
        if (!expectedNonce.equals(jwt.getClaimAsString("nonce"))) {
            throw invalid("ID token nonce mismatch");
        }
        return jwt;
    }

    private String providerForValidation() {
        return props.getProvider().trim().toLowerCase(Locale.ROOT);
    }

    private static JwtValidationException invalid(String message) {
        return new JwtValidationException(message,
            List.of(new OAuth2Error("invalid_token", message, null)));
    }
}
