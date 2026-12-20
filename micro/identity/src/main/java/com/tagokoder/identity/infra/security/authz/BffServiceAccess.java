package com.tagokoder.identity.infra.security.authz;

import com.tagokoder.identity.infra.security.VerifiedTokenClaims;
import org.springframework.security.oauth2.jwt.Jwt;
import java.util.Map;
import java.util.Arrays;

public final class BffServiceAccess {
    private BffServiceAccess() {}
    private static final String OIDC = "bank.identity.v1.OidcAuthService/";
    private static final String REG = "bank.identity.v1.OnboardingService/";
    private static final Map<String, String> SCOPES = Map.of(
        OIDC + "StartOidcLogin", "identity.oidc",
        OIDC + "CompleteOidcLogin", "identity.oidc",
        OIDC + "RefreshSession", "identity.session",
        OIDC + "LogoutSession", "identity.session",
        OIDC + "GetSessionInfo", "identity.session",
        REG + "StartRegistration", "identity.onboarding",
        REG + "VerifyRegistrationEmail", "identity.onboarding",
        REG + "ConfirmRegistrationKyc", "identity.onboarding"
    );

    public static boolean allows(Jwt jwt, String method) {
        String required = SCOPES.get(method);
        Object scope = jwt.getClaims().get("scope");
        return required != null
            && VerifiedTokenClaims.isKeycloakService(jwt, "imaginary-bank-bff-service")
            && jwt.getAudience() != null && jwt.getAudience().contains("imaginary-bank-identity-api")
            && scope instanceof String value
            && Arrays.asList(value.split(" +")).contains(required);
    }
}
