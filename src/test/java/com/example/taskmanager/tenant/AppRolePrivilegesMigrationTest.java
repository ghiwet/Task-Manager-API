package com.example.taskmanager.tenant;

import com.example.taskmanager.TestcontainersConfig;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The app role (app_rls) reaches only tenant-scoped rows (V17): every relation it can reach is a table with
 * row-level security and a policy, it owns nothing and gets no automatic grants on new tables, it can't
 * touch Flyway's history, and app_user_roles rows follow their user's tenant.
 */
class AppRolePrivilegesMigrationTest {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestcontainersConfig.POSTGRES_IMAGE);
    private static long userA;
    private static long userB;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        postgres.start();
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migrations")
                .placeholders(Map.of("app_rls_password", "app_rls_pass"))
                .load()
                .migrate();
        try (Connection c = owner(); Statement s = c.createStatement()) {
            userA = insertUser(s, "alice-roles", "tenant-a");
            userB = insertUser(s, "bob-roles", "tenant-b");
            s.execute("INSERT INTO app_user_roles (app_user_id, roles) VALUES (" + userA + ", 'ROLE_USER'), (" + userB + ", 'ROLE_ADMIN')");
        }
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    // Any relation app_rls can reach, in any non-system schema, at table or column level.
    private static final String REACHABLE = """
            FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_toast%'
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND (has_table_privilege('app_rls', c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                   OR has_any_column_privilege('app_rls', c.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
            """;

    @Test
    void everyRelationTheAppRoleCanReachIsATableWithAPolicy() throws SQLException {
        // Views (which run with their owner's rights) and tables without RLS or without a policy would let
        // app_rls read across tenants; a table with RLS but no policy silently returns nothing.
        List<String> unprotected = strings("""
                SELECT n.nspname || '.' || c.relname || ' (' || c.relkind::text || ')'
                """ + REACHABLE + """
                  AND (c.relkind NOT IN ('r', 'p') OR NOT c.relrowsecurity
                       OR NOT EXISTS (SELECT 1 FROM pg_policy p WHERE p.polrelid = c.oid))
                """);
        assertThat(unprotected).as("relations app_rls can reach without row-level security and a policy").isEmpty();
        assertThat(strings("SELECT c.relname " + REACHABLE)).as("reachable tables")
                .contains("tasks", "users", "app_user_roles", "vector_store", "outbox", "audit_log");
    }

    @Test
    void appRoleOwnsNothingAndGetsNoAutomaticGrants() throws SQLException {
        // An owner bypasses its table's RLS; default privileges would hand it every new table.
        assertThat(strings("SELECT c.relname FROM pg_class c WHERE c.relowner = 'app_rls'::regrole"))
                .as("relations owned by app_rls").isEmpty();
        assertThat(strings("""
                SELECT d.defaclobjtype::text FROM pg_default_acl d, aclexplode(d.defaclacl) a
                WHERE a.grantee = 'app_rls'::regrole
                """)).as("default privileges granted to app_rls").isEmpty();
    }

    @Test
    void appRoleCannotReadOrRewriteTheMigrationHistory() throws SQLException {
        try (Connection c = appRls(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.executeQuery("SELECT count(*) FROM flyway_schema_history"))
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> s.executeUpdate("UPDATE flyway_schema_history SET checksum = 0"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    void roleRowsFollowTheirUsersTenant() throws SQLException {
        try (Connection c = appRls()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SELECT set_config('app.current_tenant', 'tenant-a', true)");
                assertThat(roleRowUsers(s)).as("role rows visible to tenant-a").containsExactly(userA);
                assertThat(s.executeUpdate("UPDATE app_user_roles SET roles = 'ROLE_ADMIN' WHERE app_user_id = " + userB))
                        .as("update another tenant's role").isZero();
                assertThat(s.executeUpdate("DELETE FROM app_user_roles WHERE app_user_id = " + userB))
                        .as("delete another tenant's role").isZero();
                assertThatThrownBy(() -> s.execute("INSERT INTO app_user_roles (app_user_id, roles) VALUES (" + userB + ", 'ROLE_ADMIN')"))
                        .as("grant a role to another tenant's user").hasMessageContaining("row-level security");
            }
            c.rollback();
            try (Statement s = c.createStatement()) {
                // Own tenant: the registration path (insert user, then role) still works.
                s.execute("SELECT set_config('app.current_tenant', 'tenant-a', true)");
                assertThat(s.executeUpdate("INSERT INTO app_user_roles (app_user_id, roles) VALUES (" + userA + ", 'ROLE_ADMIN')")).isEqualTo(1);
            }
            c.rollback();
            try (Statement s = c.createStatement()) {
                assertThat(roleRowUsers(s)).as("no tenant bound: default deny").isEmpty();
            }
            c.rollback();
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection c = owner(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static List<Long> roleRowUsers(Statement s) throws SQLException {
        List<Long> users = new ArrayList<>();
        try (ResultSet rs = s.executeQuery("SELECT app_user_id FROM app_user_roles ORDER BY app_user_id")) {
            while (rs.next()) {
                users.add(rs.getLong(1));
            }
        }
        return users;
    }

    private static long insertUser(Statement s, String username, String tenant) throws SQLException {
        try (ResultSet rs = s.executeQuery("INSERT INTO users (username, password, enabled, tenant_id) VALUES ('"
                + username + "', 'x', true, '" + tenant + "') RETURNING id")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static Connection appRls() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "app_rls", "app_rls_pass");
    }
}
