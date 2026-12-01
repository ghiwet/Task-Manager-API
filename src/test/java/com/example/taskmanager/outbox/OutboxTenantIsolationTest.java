package com.example.taskmanager.outbox;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import com.example.taskmanager.dto.TaskCreateDto;
import com.example.taskmanager.service.TaskService;
import com.example.taskmanager.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Threat #21: the outbox holds every tenant's events (titles and descriptions), so outside the relay
 * the app role must not read them, and request code may stage events only for its own tenant. Runs
 * as app_rls so RLS applies; checks the stored rows through the container superuser.
 */
@SpringBootTest
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false",
        "outbox.relay.poll-interval-ms=3600000"
})
class OutboxTenantIsolationTest extends AbstractIntegrationTest {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestcontainersConfig.POSTGRES_IMAGE);

    static {
        postgres.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_rls");
        registry.add("spring.datasource.password", () -> "app_rls_pass");
    }

    @Autowired
    private TaskService taskService;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    @Test
    void stagedEventsCarryTheirTenantAndAreHiddenOutsideTheRelay() throws SQLException {
        TenantContext.setTenantId("tenant-a");
        Long taskId = taskService.createTask(new TaskCreateDto("secret plan", "d", false), "alice").getId();

        assertThat(superuserQuery("SELECT tenant_id FROM outbox WHERE aggregate_id = '" + taskId + "'"))
                .isEqualTo("tenant-a");
        assertThat(outboxRepository.count()).as("even its own tenant can't read the outbox").isZero();
        TenantContext.setTenantId("tenant-b");
        assertThat(outboxRepository.count()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    @Test
    void requestCodeCannotStageEventsForAnotherTenant() {
        TenantContext.setTenantId("tenant-a");
        OutboxEvent forged = OutboxEvent.builder()
                .aggregateType("task").aggregateId("1").eventType("CREATED").topic("task-events")
                .tenantId("tenant-b")
                .payload("{\"tenantId\":\"tenant-b\"}")
                .build();

        assertThatThrownBy(() -> outboxRepository.saveAndFlush(forged))
                .isInstanceOf(DataAccessException.class)
                .hasStackTraceContaining("row-level security");
    }

    @Test
    void relayStillPublishesEveryTenantsEvents() throws SQLException {
        TenantContext.setTenantId("tenant-a");
        Long a = taskService.createTask(new TaskCreateDto("from a", "d", false), "alice").getId();
        TenantContext.setTenantId("tenant-b");
        Long b = taskService.createTask(new TaskCreateDto("from b", "d", false), "bob").getId();
        TenantContext.clear();

        outboxRelay.relay();

        assertThat(superuserQuery("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL AND aggregate_id IN ('"
                + a + "', '" + b + "')")).isEqualTo("2");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox", Long.class))
                .as("relay mode ended with the relay's transaction").isZero();
    }

    private static String superuserQuery(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
