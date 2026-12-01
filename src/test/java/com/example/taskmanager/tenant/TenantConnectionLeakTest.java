package com.example.taskmanager.tenant;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import com.example.taskmanager.dto.TaskCreateDto;
import com.example.taskmanager.model.Task;
import com.example.taskmanager.repository.TaskRepository;
import com.example.taskmanager.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Threat #25: the tenant is a session variable on a pooled connection, so it must never survive into
 * the next borrower, whatever happened in the previous unit of work. The pool has one connection, so
 * every borrow gets the connection the previous step used. Runs as app_rls so RLS applies.
 */
@SpringBootTest
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=1",
        "outbox.relay.poll-interval-ms=3600000"
})
class TenantConnectionLeakTest extends AbstractIntegrationTest {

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

    private static final String TENANT = "tenant-leak";

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private DataSource dataSource;

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    // What a borrower that doesn't go through Hibernate's tenant-aware path sees.
    private String tenantOnNextBorrow() {
        return jdbcTemplate.queryForObject("SELECT coalesce(current_setting('app.current_tenant', true), '')", String.class);
    }

    @Test
    void committedTenantWorkLeavesNoTenantOnTheConnection() {
        TenantContext.setTenantId(TENANT);
        taskService.createTask(new TaskCreateDto("committed", "d", false), "leaker");
        TenantContext.clear();

        assertThat(tenantOnNextBorrow()).isEmpty();
    }

    @Test
    void rolledBackTransactionLeavesNoTenantOnTheConnection() {
        TenantContext.setTenantId(TENANT);
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            taskRepository.saveAndFlush(task("rolled back", "d"));
            throw new IllegalStateException("fail mid-transaction");
        })).isInstanceOf(IllegalStateException.class);
        TenantContext.clear();

        assertThat(tenantOnNextBorrow()).isEmpty();
    }

    @Test
    void failedStatementLeavesNoTenantOnTheConnection() {
        TenantContext.setTenantId(TENANT);
        // V11/V13's CHECK aborts the transaction mid-flight.
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status ->
                taskRepository.saveAndFlush(task("too long", "a".repeat(5000)))))
                .isInstanceOf(RuntimeException.class);
        TenantContext.clear();

        assertThat(tenantOnNextBorrow()).isEmpty();
    }

    // A connection handed back with a tenant still set (a skipped or undone clear) is reset on borrow.
    @Test
    void connectionReturnedWithATenantIsResetOnTheNextBorrow() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.current_tenant', '" + TENANT + "', false)");
        }

        assertThat(tenantOnNextBorrow()).isEmpty();
    }

    @Test
    void workWithNoTenantBoundSeesNoTenantRows() {
        TenantContext.setTenantId(TENANT);
        taskService.createTask(new TaskCreateDto("visible only to its tenant", "d", false), "leaker");
        TenantContext.clear();

        assertThat(taskRepository.findAll()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isZero();
    }

    private static Task task(String title, String description) {
        Task task = new Task();
        task.setTitle(title);
        task.setDescription(description);
        task.setOwner("leaker");
        task.setTenantId(TENANT);
        return task;
    }
}
