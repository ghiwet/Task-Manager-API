-- Least privilege for the app role (app_rls): no access to Flyway's history, tenant-scoped role rows,
-- and no automatic grants on future tables (each migration grants what the app needs, as V6/V7 do).

-- V5's GRANT ... ON ALL TABLES included the history table; only Flyway (the owner) needs it.
REVOKE ALL ON ${flyway:table} FROM app_rls;

-- V5's default privileges handed app_rls every new table, with or without RLS.
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM app_rls;
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM app_rls;

-- app_user_roles has no tenant_id: a row is visible/writable only if its user is (users' RLS applies
-- inside the subquery).
CREATE INDEX IF NOT EXISTS idx_app_user_roles_user ON app_user_roles (app_user_id);
ALTER TABLE app_user_roles ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_app_user_roles ON app_user_roles
    USING (EXISTS (SELECT 1 FROM users u WHERE u.id = app_user_id))
    WITH CHECK (EXISTS (SELECT 1 FROM users u WHERE u.id = app_user_id));
