package com.tagokoder.account.infra.security.grpc;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.tagokoder.account.infra.security.authz.RouteAuthzRegistry;
import com.tagokoder.account.infra.security.authz.AuthzMode;

class RecipientLookupLimiterTest {
    @Test void limitsEachCustomerIndependently() {
        var limiter = new RecipientLookupLimiter();
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire("customer-a"));
        assertFalse(limiter.tryAcquire("customer-a"));
        assertTrue(limiter.tryAcquire("customer-b"));
    }
    @Test void lookupRequiresAuthorizationAndCustomerLink() {
        var registry = new RouteAuthzRegistry();
        var route = registry.get(RouteAuthzRegistry.RECIPIENT_LOOKUP_ROUTE);
        assertEquals("accounts:lookup", route.actionId());
        assertEquals(AuthzMode.AUTHZ, route.mode());
        assertTrue(route.requireCustomerLink());
        assertEquals(RouteAuthzRegistry.T_RECIPIENT_LOOKUP, route.resourceTemplate());
        assertNull(registry.get("unknown/route"));
    }
}
