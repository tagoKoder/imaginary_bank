package com.tagokoder.account.infra.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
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
        JwtDecoder base = JwtDecoders.fromIssuerLocation(issuer);
        if (!(base instanceof NimbusJwtDecoder decoder))
            throw new IllegalStateException("Expected NimbusJwtDecoder");
        OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(issuer);
        OAuth2TokenValidator<Jwt> tokenKind = jwt -> {
            String tokenUse = jwt.getClaimAsString("token_use");
            boolean valid = "cognito".equalsIgnoreCase(provider)
                ? "access".equals(tokenUse)
                : "keycloak".equalsIgnoreCase(provider) && jwt.getClaimAsString("nonce") == null
                    && jwt.getAudience() != null && jwt.getAudience().contains(audience);
            // In Keycloak only audience-mapped access tokens for the API are accepted.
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
