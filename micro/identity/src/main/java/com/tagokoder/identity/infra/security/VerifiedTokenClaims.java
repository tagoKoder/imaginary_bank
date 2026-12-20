package com.tagokoder.identity.infra.security;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;

/** Interpret only already signature-verified claims. Not a JWT decoder. */
public final class VerifiedTokenClaims {
    private VerifiedTokenClaims() {}

    public static boolean hasValidLifetimeAndSubject(Jwt jwt, Instant now) {
        Object sub = jwt.getClaims().get("sub");
        return sub instanceof String s && !s.isBlank()
            && jwt.getExpiresAt() != null && now.isBefore(jwt.getExpiresAt())
            && (jwt.getNotBefore() == null || !now.isBefore(jwt.getNotBefore()));
    }

    public static boolean isAccessToken(Map<String, Object> c, String provider) {
        if ("cognito".equalsIgnoreCase(provider))
            return "access".equals(c.get("token_use"))
                && c.get("client_id") instanceof String client && !client.isBlank();
        if (!"keycloak".equalsIgnoreCase(provider) || c.containsKey("token_use")
                || !"Bearer".equals(c.get("typ"))) return false;
        Object azp = c.get("azp");
        return azp instanceof String s && !s.isBlank()
            && (!c.containsKey("client_id") || azp.equals(c.get("client_id")));
    }

    public static boolean isKeycloakUser(Jwt jwt) {
        Map<String, Object> c = jwt.getClaims();
        return isAccessToken(c, "keycloak") && "imaginary-bank-bff".equals(c.get("azp"));
    }

    public static boolean isKeycloakService(Jwt jwt, String expectedClient) {
        Map<String, Object> c = jwt.getClaims();
        return expectedClient != null && !expectedClient.isBlank()
            && !"imaginary-bank-bff".equals(expectedClient)
            && isAccessToken(c, "keycloak") && expectedClient.equals(c.get("azp"))
            && ("service-account-" + expectedClient).equals(c.get("preferred_username"))
            && !verifiedMfa(c.get("amr"));
    }

    public static boolean verifiedMfa(Object raw) {
        if (!(raw instanceof Collection<?> methods)) return false;
        boolean pwd = false, otp = false, mfa = false;
        for (Object method : methods) {
            if (!(method instanceof String value)) return false;
            if ("pwd".equals(value)) pwd = true;
            if ("otp".equals(value)) otp = true;
            if ("mfa".equals(value)) mfa = true;
        }
        return mfa || (pwd && otp);
    }
}
