package com.example.taskmanager.outbox;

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
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V14 backfills outbox.tenant_id from rows staged before it: from the payload, else from the task,
 * and drops rows no tenant can be found for, so the NOT NULL step never blocks the migration. New rows
 * can't use the unresolved-tenant sentinel (threat #21 / #52).
 */
class OutboxTenantMigrationTest {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestcontainersConfig.POSTGRES_IMAGE);

    @BeforeAll
    static void start() {
        postgres.start();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    private static void migrateTo(String target) {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migrations")
                .placeholders(Map.of("app_rls_password", "app_rls_pass"))
                .target(target)
                .load()
                .migrate();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    @Test
    void legacyRowsGetATenantOrAreDropped() throws SQLException {
        migrateTo("13");
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO tasks (id, title, completed, owner, tenant_id) VALUES (500, 't', false, 'u', 'tenant-task')");
            s.execute(stage("from-payload", "1", "{\"tenantId\":\"tenant-payload\"}"));
            s.execute(stage("from-task", "500", "{}"));
            s.execute(stage("orphan", "999", "{}"));
            s.execute(stage("sentinel", "1", "{\"tenantId\":\"__unresolved__\"}"));
        }

        migrateTo("14");

        Map<String, String> tenants = new HashMap<>();
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT event_type, tenant_id FROM outbox")) {
            while (rs.next()) {
                tenants.put(rs.getString(1), rs.getString(2));
            }
        }
        assertThat(tenants).containsExactlyInAnyOrderEntriesOf(Map.of(
                "from-payload", "tenant-payload",
                "from-task", "tenant-task"));

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("INSERT INTO outbox (aggregate_type, aggregate_id, event_type, topic, payload, tenant_id) "
                    + "VALUES ('task', '1', 'new-sentinel', 'task-events', '{}', '__unresolved__')"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("chk_outbox_tenant_resolved");
        }
    }

    private static String stage(String eventType, String aggregateId, String payload) {
        return "INSERT INTO outbox (aggregate_type, aggregate_id, event_type, topic, payload) "
                + "VALUES ('task', '" + aggregateId + "', '" + eventType + "', 'task-events', '" + payload + "')";
    }
}
