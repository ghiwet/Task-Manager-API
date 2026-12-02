package com.example.taskmanager.tenant;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.function.Supplier;

/**
 * Holds the tenant for the current request thread. Populated by {@link TenantFilter}
 * from the JWT and bound by {@link TenantTransactionManager} to each transaction's
 * {@code app.current_tenant}, the setting row-level security filters on.
 */
public final class TenantContext {

    /**
     * Bound when no tenant is resolved. A reserved sentinel no real tenant uses, so RLS matches no
     * rows and default-denies instead of falling back to a populated bucket (e.g. {@code 'default'}).
     */
    public static final String UNRESOLVED_TENANT = "__unresolved__";

    private static final ThreadLocal<String> CURRENT_TENANT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static void setTenantId(String tenantId) {
        CURRENT_TENANT.set(tenantId);
    }

    public static String getTenantId() {
        String tenantId = CURRENT_TENANT.get();
        return tenantId != null ? tenantId : UNRESOLVED_TENANT;
    }

    public static void clear() {
        CURRENT_TENANT.remove();
    }

    /**
     * Runs {@code work} as {@code tenantId} (e.g. an event's tenant), then restores the previous
     * tenant. The database tenant is bound when a transaction begins, so this must start outside one:
     * inside an active transaction the work would join it and still run as the outer tenant.
     */
    public static <T> T runAs(String tenantId, Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TenantContext.runAs must not be called inside a transaction");
        }
        String previous = CURRENT_TENANT.get();
        CURRENT_TENANT.set(tenantId);
        try {
            return work.get();
        } finally {
            if (previous != null) {
                CURRENT_TENANT.set(previous);
            } else {
                CURRENT_TENANT.remove();
            }
        }
    }
}
