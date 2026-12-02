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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Threat #21: the outbox holds every tenant's events (titles and descriptions), so the app role may
 * only stage events for its own tenant and can't read or change any row directly; the relay works
 * through V14's owner-run functions. Runs as app_rls; checks stored rows through the container superuser.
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

    @Autowired
    private TransactionTemplate transactionTemplate;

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
        assertThatThrownBy(() -> outboxRepository.count()).as("even its own tenant can't read the outbox")
                .hasStackTraceContaining("permission denied");
        assertCannotReadOutbox();
    }

    // The old relay-mode switch (a custom GUC any session could set) no longer opens anything.
    @Test
    void settingTheOldRelayFlagDoesNotUnlockTheOutbox() {
        TenantContext.setTenantId("tenant-a");
        taskService.createTask(new TaskCreateDto("still hidden", "d", false), "alice");

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.queryForObject("SELECT set_config('app.outbox_relay', 'on', true)", String.class);
            jdbcTemplate.queryForObject("SELECT count(*) FROM outbox", Long.class);
        })).hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE outbox SET published_at = now()"))
                .hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM outbox")).hasStackTraceContaining("permission denied");
    }

    @Test
    void relayFunctionsOnlyClaimPendingRowsAndPruneOnTheFixedRetention() throws SQLException {
        TenantContext.setTenantId("tenant-a");
        Long recent = taskService.createTask(new TaskCreateDto("recent", "d", false), "alice").getId();
        Long old = taskService.createTask(new TaskCreateDto("old", "d", false), "alice").getId();
        TenantContext.clear();
        superuserUpdate("UPDATE outbox SET published_at = now() - interval '100 hours' WHERE aggregate_id = '" + old + "'");
        superuserUpdate("UPDATE outbox SET published_at = now() - interval '1 hour' WHERE aggregate_id = '" + recent + "'");

        List<OutboxEvent> claimed = transactionTemplate.execute(status -> outboxRepository.claimUnpublishedBatch(500));
        assertThat(claimed).extracting(OutboxEvent::getAggregateId)
                .as("published history is not readable through the claim").doesNotContain(String.valueOf(old), String.valueOf(recent));

        outboxRelay.cleanupPublished();

        assertThat(superuserQuery("SELECT count(*) FROM outbox WHERE aggregate_id = '" + old + "'")).isEqualTo("0");
        assertThat(superuserQuery("SELECT count(*) FROM outbox WHERE aggregate_id = '" + recent + "'")).isEqualTo("1");
    }

    private void assertCannotReadOutbox() {
        assertThatThrownBy(() -> jdbcTemplate.queryForObject("SELECT count(*) FROM outbox", Long.class))
                .isInstanceOf(DataAccessException.class)
                .hasStackTraceContaining("permission denied");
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
        assertCannotReadOutbox();
    }

    private static void superuserUpdate(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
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
