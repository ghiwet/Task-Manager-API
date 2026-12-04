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
 * Rows staged before V14 get their tenant from the payload (every TaskEvent has carried one since the
 * outbox existed), and a database already on V14 upgrades through V15: relay mode is gone, the relay
 * functions exist, no row is dropped, and new rows can't use the unresolved-tenant sentinel (threat
 * #21 / #52); older sentinel rows are kept but marked published, since no consumer can apply them, and
 * V16 then deletes them (its UPDATE couldn't touch them under V15's CHECK).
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
    void legacyRowsKeepTheirTenantAndADatabaseOnV14UpgradesThroughV15() throws SQLException {
        migrateTo("13");
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(stage("CREATED", "1", "{\"tenantId\":\"tenant-a\"}"));
            s.execute(stage("DELETED", "2", "{\"tenantId\":\"tenant-b\"}"));
            // With text, as rows staged before ids-only events had: V16's UPDATE would hit V15's CHECK on it.
            s.execute(stage("LEGACY", "3", "{\"tenantId\":\"__unresolved__\",\"title\":\"orphan plan\"}"));
        }

        migrateTo("14");
        migrateTo("15");

        Map<String, String> tenants = new HashMap<>();
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT event_type, tenant_id FROM outbox")) {
            while (rs.next()) {
                tenants.put(rs.getString(1), rs.getString(2));
            }
        }
        assertThat(tenants).as("no staged event is dropped").containsExactlyInAnyOrderEntriesOf(Map.of(
                "CREATED", "tenant-a", "DELETED", "tenant-b", "LEGACY", "__unresolved__"));

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(count(s, "SELECT count(*) FROM outbox WHERE event_type = 'LEGACY' AND published_at IS NOT NULL"))
                    .as("sentinel rows are kept but never relayed").isEqualTo(1);
            assertThat(count(s, "SELECT count(*) FROM outbox WHERE event_type <> 'LEGACY' AND published_at IS NULL"))
                    .as("real events still pending").isEqualTo(2);
            assertThat(count(s, "SELECT count(*) FROM pg_policies WHERE tablename = 'outbox' AND policyname = 'outbox_relay'"))
                    .as("relay mode removed").isZero();
            assertThat(count(s, "SELECT count(*) FROM pg_proc WHERE proname IN "
                    + "('outbox_claim_batch', 'outbox_mark_published', 'outbox_prune_published')")).isEqualTo(3);
            assertThatThrownBy(() -> s.execute("INSERT INTO outbox (aggregate_type, aggregate_id, event_type, topic, payload, tenant_id) "
                    + "VALUES ('task', '4', 'NEW', 'task-events', '{}', '__unresolved__')"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("chk_outbox_tenant_resolved");
        }

        migrateTo("latest");
        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(count(s, "SELECT count(*) FROM outbox WHERE event_type = 'LEGACY'")).as("V16 deletes sentinel rows").isZero();
            assertThat(count(s, "SELECT count(*) FROM outbox WHERE event_type <> 'LEGACY' AND published_at IS NULL"))
                    .as("real events untouched and still pending").isEqualTo(2);
        }
    }

    private static long count(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String stage(String eventType, String aggregateId, String payload) {
        return "INSERT INTO outbox (aggregate_type, aggregate_id, event_type, topic, payload) "
                + "VALUES ('task', '" + aggregateId + "', '" + eventType + "', 'task-events', '" + payload + "')";
    }
}
