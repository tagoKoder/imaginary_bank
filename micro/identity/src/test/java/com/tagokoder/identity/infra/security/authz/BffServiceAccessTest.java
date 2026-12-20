package com.tagokoder.identity.infra.security.authz;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BffServiceAccessTest {
    private static final String SESSION = "bank.identity.v1.OidcAuthService/GetSessionInfo";
    private static Jwt jwt(String client, String scope, String audience) {
        return Jwt.withTokenValue("test")
            .header("alg","RS256").subject("test-subject")
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
            .claim("typ","Bearer").claim("azp",client)
            .claim("preferred_username","service-account-"+client)
            .claim("scope",scope).audience(List.of("imaginary-bank-api",audience)).build();
    }
    @Test void requiredServiceAndDestinationAndScope() {
        assertTrue(BffServiceAccess.allows(jwt("imaginary-bank-bff-service","identity.session","imaginary-bank-identity-api"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-bff","identity.session","imaginary-bank-identity-api"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-ledger-service","identity.session","imaginary-bank-identity-api"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-bff-service","identity.oidc","imaginary-bank-identity-api"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-bff-service","identity.session.extra","imaginary-bank-identity-api"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-bff-service","identity.session","wrong-target"),SESSION));
        assertFalse(BffServiceAccess.allows(jwt("imaginary-bank-bff-service","identity.session","imaginary-bank-identity-api"),"bank.identity.v1.OnboardingService/ActivateRegistration"));
    }
    @Test void registryEnsuresServiceOnlyAndUserRoutesRemainSeparate() {
        var registry=new RouteAuthzRegistry();
        assertEquals(AuthzMode.SERVICE_ONLY,registry.get(SESSION).mode());
        assertEquals(AuthzMode.AUTHN_ONLY,registry.get("bank.identity.v1.OnboardingService/ActivateRegistration").mode());
        assertEquals(AuthzMode.AUTHN_ONLY,registry.get("bank.identity.v1.PrincipalService/ResolvePrincipal").mode());
        assertNull(registry.get("unknown"));
    }
}
