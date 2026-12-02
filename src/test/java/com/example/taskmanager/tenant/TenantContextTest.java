package com.example.taskmanager.tenant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TenantContextTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void unresolvedTenantIsASentinelThatIsNotARealBucket() {
        // No tenant bound: must resolve to the deny sentinel, never the populated 'default' bucket.
        assertEquals(TenantContext.UNRESOLVED_TENANT, TenantContext.getTenantId());
        assertNotEquals("default", TenantContext.getTenantId());
    }

    @Test
    void returnsBoundTenantWhenSet() {
        TenantContext.setTenantId("tenant-a");
        assertEquals("tenant-a", TenantContext.getTenantId());
    }

    @Test
    void fallsBackToSentinelAfterClear() {
        TenantContext.setTenantId("tenant-a");
        TenantContext.clear();
        assertEquals(TenantContext.UNRESOLVED_TENANT, TenantContext.getTenantId());
    }

    @Test
    void runAsRestoresThePreviousTenant() {
        TenantContext.setTenantId("outer");
        String seen = TenantContext.runAs("event-tenant", TenantContext::getTenantId);
        assertEquals("event-tenant", seen);
        assertEquals("outer", TenantContext.getTenantId());
    }

    // Inside a transaction the tenant is already bound, so switching it there would be silently ignored.
    @Test
    void runAsRefusesToRunInsideATransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, () -> TenantContext.runAs("event-tenant", () -> null));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
