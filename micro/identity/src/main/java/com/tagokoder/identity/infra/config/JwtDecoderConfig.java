package com.tagokoder.identity.infra.config;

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

import com.tagokoder.identity.application.AppProps;
import com.tagokoder.identity.application.OidcProperties;

@Configuration
public class JwtDecoderConfig {

    @Bean
    public JwtDecoder jwtDecoder(AppProps appProps, OidcProperties oidc) {
        String issuer = appProps.security().issuerUri();
        String audience = appProps.security().audience();
        if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank()) {
            throw new IllegalStateException("JWT issuer and audience must be configured in every environment");
        }
        issuer = issuer.replaceAll("/+$", "");
        JwtDecoder base = JwtDecoders.fromIssuerLocation(issuer);
        if (!(base instanceof NimbusJwtDecoder decoder)) {
            throw new IllegalStateException("Expected NimbusJwtDecoder");
        }
        final String expectedAudience = audience;
        final boolean cognito = "cognito".equalsIgnoreCase(oidc.getProvider());
        OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
            if (jwt.getAudience() != null && jwt.getAudience().contains(expectedAudience)) {
                return OAuth2TokenValidatorResult.success();
            }
            if (cognito && expectedAudience.equals(jwt.getClaimAsString("client_id"))) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                new OAuth2Error("invalid_token", "JWT audience/client mismatch", null));
        };
        OAuth2TokenValidator<Jwt> accessTokenType = jwt -> {
            if (cognito && !"access".equals(jwt.getClaimAsString("token_use"))) {
                return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Cognito access token required", null));
            }
            if (!cognito && jwt.hasClaim("nonce")) {
                // Keycloak ID tokens normally carry nonce; do not use them as API access tokens.
                return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "ID token must not authorize API calls", null));
            }
            return OAuth2TokenValidatorResult.success();
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(issuer), audienceValidator, accessTokenType));
        return decoder;
    }
}
