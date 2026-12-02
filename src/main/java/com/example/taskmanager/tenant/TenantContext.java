package com.example.taskmanager.tenant;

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
}
