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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// Threats #33, #35: V16 strips the text from events staged before task events became ids-only.
class OutboxPayloadMigrationTest {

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

    @Test
    void stagedEventsLoseTheirText() throws SQLException {
        migrateTo("15");
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("INSERT INTO outbox (aggregate_type, aggregate_id, event_type, topic, tenant_id, payload) VALUES "
                    + "('task', '1', 'CREATED', 'task-events', 'tenant-a', '{\"taskId\":1,\"title\":\"secret plan\","
                    + "\"description\":\"d\",\"completed\":false,\"owner\":\"alice\",\"tenantId\":\"tenant-a\","
                    + "\"eventType\":\"CREATED\",\"timestamp\":\"t\"}')");
        }

        migrateTo("latest");

        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT payload::text FROM outbox WHERE aggregate_id = '1'")) {
            rs.next();
            assertThat(rs.getString(1))
                    .doesNotContain("secret plan").doesNotContain("title").doesNotContain("owner").doesNotContain("description")
                    .contains("\"taskId\": 1").contains("\"tenantId\": \"tenant-a\"").contains("\"eventType\": \"CREATED\"");
        }
    }
}
