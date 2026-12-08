# 🏢 Multi-Tenancy (Row-Level Security)

[← Back to the README](../README.md)

Tasks and users are scoped to a tenant via a `tenant_id` column, and isolation is enforced by **PostgreSQL
row-level security** — at the database layer, not just in application code. Even a query that forgets its
`WHERE` clause (or a future bug) physically cannot return another tenant's rows.

**How a request's tenant reaches the database:**

```
JWT  tenant_id claim
  → TenantFilter            (reads the claim, binds it to a request-scoped TenantContext)
  → TenantTransactionManager(at the start of every transaction runs
                             set_config('app.current_tenant', …, true), transaction-scoped, so
                             PostgreSQL drops it at commit/rollback and a pooled connection never
                             carries a tenant into the next request, threat #25; repositories
                             default to read-only transactions so no query runs without one)
  → RLS policy              (USING / WITH CHECK: tenant_id = current_setting('app.current_tenant'))
```

Every relation the app's `app_rls` role can reach is a table with RLS enabled and a policy; it owns nothing,
gets no automatic grants on new tables (each migration grants what the app needs), and can't touch Flyway's
history (`V17`; `AppRolePrivilegesMigrationTest` fails otherwise, including on views and column grants).
`app_user_roles` has no `tenant_id`, so its policy makes a role row visible and writable only if its user is.

The tenant comes from a custom `tenant_id` claim, added in Keycloak via a user attribute and a protocol
mapper (see `keycloak/realm-export.json`). `current_setting('app.current_tenant', true)` returns `NULL`
when unset, so a missing tenant context matches **no rows** (default deny) rather than erroring.

A missing tenant also **fails closed** for writes. `TenantFilter` rejects an authenticated `/api/**`
request whose JWT has no usable `tenant_id` with **403** (browser sessions never authenticate `/api/**`;
they get `401`). Otherwise such callers would run under the internal `__unresolved__` sentinel: reads
would see nothing, but writes would succeed. As a database backstop, `V10` adds
`CHECK (tenant_id <> '__unresolved__')` to every tenant-scoped table.

**Two database roles** make this airtight (RLS does not apply to a table's owner or a superuser):

| Role | Used by | Privilege | RLS |
|------|---------|-----------|-----|
| `app_rls` | the application at runtime | non-owner, DML only | **enforced** |
| `taskuser` | Flyway migrations | owner / superuser | bypassed (so migrations run) |

The app connects as the least-privilege `app_rls` role (`spring.datasource.*`), while Flyway connects as the
privileged owner (`spring.flyway.user`). The `app_rls` role, its grants, and the policies are created in the
`V5__enable_rls.sql` migration. In Kubernetes these two roles' credentials are kept apart at the pod level
too — Flyway runs in its own migration Job, not the long-running app pod (see the Helm section of [Deployment](deployment.md)).

`TenantIsolationTest` connects the app as `app_rls` and proves isolation holds — including cases where the
same owner exists in two tenants, so only RLS (not the owner filter) can block cross-tenant access.
