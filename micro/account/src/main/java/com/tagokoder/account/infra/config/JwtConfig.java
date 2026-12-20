package com.tagokoder.account.infra.config;

import java.time.Instant;
import com.tagokoder.account.infra.security.VerifiedTokenClaims;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

@Configuration
public class JwtConfig {
    @Bean
    JwtDecoder jwtDecoder(AppProps props, @Value("${OIDC_PROVIDER:cognito}") String provider) {
        String issuer = props.security().issuerUri();
        String audience = props.security().audience();
        if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank())
            throw new IllegalStateException("JWT issuer and audience are required");
        issuer = issuer.replaceAll("/+$", "");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withIssuerLocation(issuer)
            .jwsAlgorithm(SignatureAlgorithm.RS256).build();
        OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(issuer);
        OAuth2TokenValidator<Jwt> tokenKind = jwt -> {
            boolean valid = VerifiedTokenClaims.isAccessToken(jwt.getClaims(), provider)
                && VerifiedTokenClaims.hasValidLifetimeAndSubject(jwt, Instant.now());
            return valid ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Wrong token kind", null));
        };
        OAuth2TokenValidator<Jwt> expectedAudience = jwt -> {
            boolean valid = "cognito".equalsIgnoreCase(provider)
                ? audience.equals(jwt.getClaimAsString("client_id")) || jwt.getAudience() != null && jwt.getAudience().contains(audience)
                : jwt.getAudience() != null && jwt.getAudience().contains(audience);
            return valid ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Wrong audience", null));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuerValidator, tokenKind, expectedAudience));
        return decoder;
    }
}
