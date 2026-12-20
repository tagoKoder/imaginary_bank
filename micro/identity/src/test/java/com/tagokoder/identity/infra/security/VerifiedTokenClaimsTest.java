package com.tagokoder.identity.infra.security;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedTokenClaimsTest {
    @Test void tokenKindsAreExclusive() {
        assertTrue(VerifiedTokenClaims.isAccessToken(Map.of("typ","Bearer","azp","imaginary-bank-bff"), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("typ","ID","azp","imaginary-bank-bff"), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("typ","Refresh","azp","imaginary-bank-bff"), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("azp","imaginary-bank-bff"), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("typ","Bearer","azp",""), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("typ","Bearer","azp","a","client_id","b"), "keycloak"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("typ","Bearer","azp","a","token_use","access"), "keycloak"));
        assertTrue(VerifiedTokenClaims.isAccessToken(Map.of("token_use","access","client_id","test-client"), "cognito"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("token_use","id"), "cognito"));
        assertFalse(VerifiedTokenClaims.isAccessToken(Map.of("token_use","access"), "unknown"));
    }

    @Test void mfaRequiresRealEvidence() {
        assertTrue(VerifiedTokenClaims.verifiedMfa(List.of("pwd","otp")));
        assertTrue(VerifiedTokenClaims.verifiedMfa(List.of("mfa")));
        for (Object invalid : List.of("mfa", List.of("pwd"), List.of("otp"), List.of("mfa",true), List.of("pwd","pwd"), List.of())) {
            assertFalse(VerifiedTokenClaims.verifiedMfa(invalid));
        }
        assertFalse(VerifiedTokenClaims.verifiedMfa(null));
    }

    private Jwt token(String client, String name, Instant expiry) {
        var b = Jwt.withTokenValue("fixture").header("alg","RS256")
            .claim("sub","fixture-sub").claim("typ","Bearer").claim("azp",client)
            .claim("preferred_username", name);
        if (expiry != null) b.expiresAt(expiry);
        return b.build();
    }

    @Test void userAndServiceCannotBeSubstituted() {
        Instant now = Instant.now();
        Jwt user = token("imaginary-bank-bff","customer",now.plusSeconds(60));
        Jwt ledger = token("imaginary-bank-ledger-service","service-account-imaginary-bank-ledger-service",now.plusSeconds(60));
        assertTrue(VerifiedTokenClaims.isKeycloakUser(user));
        assertFalse(VerifiedTokenClaims.isKeycloakUser(ledger));
        assertFalse(VerifiedTokenClaims.isKeycloakService(user,"imaginary-bank-ledger-service"));
        assertTrue(VerifiedTokenClaims.isKeycloakService(ledger,"imaginary-bank-ledger-service"));
        assertFalse(VerifiedTokenClaims.isKeycloakService(ledger,"imaginary-bank-account-service"));
        assertFalse(VerifiedTokenClaims.isKeycloakService(token("imaginary-bank-ledger-service","other",now.plusSeconds(60)), "imaginary-bank-ledger-service"));
    }

    @Test void lifetimeIsRequiredAndUnexpired() {
        Instant now = Instant.now();
        assertTrue(VerifiedTokenClaims.hasValidLifetimeAndSubject(token("imaginary-bank-bff","user",now.plusSeconds(60)),now));
        assertFalse(VerifiedTokenClaims.hasValidLifetimeAndSubject(token("imaginary-bank-bff","user",now.minusSeconds(1)),now));
        assertFalse(VerifiedTokenClaims.hasValidLifetimeAndSubject(token("imaginary-bank-bff","user",null),now));
    }
}
