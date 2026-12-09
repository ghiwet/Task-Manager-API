package com.example.taskmanager.search;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import com.example.taskmanager.event.TaskEvent;
import com.example.taskmanager.event.TaskEventType;
import com.example.taskmanager.model.Task;
import com.example.taskmanager.repository.TaskRepository;
import com.example.taskmanager.tenant.TenantContext;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Verifies event-driven indexing: a CREATED task event lands in Elasticsearch, and a DELETED event
 * removes it. Threat #23: a forged CREATED event (no backing row in Postgres) indexes nothing, since the
 * consumer reloads from the database, and a DELETED event claiming another tenant leaves the document,
 * since Elasticsearch has no RLS and the indexer checks the document's own tenant. Runs against the
 * suite's shared secured Elasticsearch.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class TaskSearchIndexTest extends AbstractIntegrationTest {

    // The shared secured Elasticsearch, as the app's least-privilege user (threat #30).
    @DynamicPropertySource
    static void elasticsearch(DynamicPropertyRegistry registry) {
        TestcontainersConfig.registerElasticsearch(registry, TestcontainersConfig.sharedElasticsearch());
    }

    @Autowired
    private TaskSearchIndexConsumer consumer;

    @Autowired
    private TaskSearchRepository repository;

    @Autowired
    private TaskRepository taskRepository;

    @BeforeEach
    void startFromAnEmptyIndex() {
        SearchTestSupport.clearTasksIndex(repository);
    }

    @Test
    void indexesAndRemovesTasksFromEvents() {
        Long taskId = persistTask("buy milk", "tenant-a", "alice");

        consumer.onTaskEvent(record(event(TaskEventType.CREATED, taskId, "tenant-a")));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(repository.findById(String.valueOf(taskId))).isPresent());

        consumer.onTaskEvent(record(event(TaskEventType.DELETED, taskId, "tenant-a")));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(repository.findById(String.valueOf(taskId))).isEmpty());
    }

    @Test
    void forgedEventWithNoBackingRowIsNotIndexed() {
        // No Task row exists for this id -- a real event is only ever emitted alongside an actual
        // DB write (the outbox pattern), so this simulates a forged/stale event.
        long forgedTaskId = 999_999L;

        consumer.onTaskEvent(record(event(TaskEventType.CREATED, forgedTaskId, "tenant-a")));

        // Give the (non-)write a moment, then assert it never lands.
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(repository.findById(String.valueOf(forgedTaskId))).isEmpty());
    }

    @Test
    void forgedDeleteFromAnotherTenantLeavesTheDocument() {
        // Threat #23: Elasticsearch has no RLS and the row is gone by delete time, so the indexer checks the
        // indexed document's own tenant; a delete event claiming tenant-b can't remove tenant-a's document.
        Long taskId = persistTask("pay rent", "tenant-a", "alice");
        consumer.onTaskEvent(record(event(TaskEventType.CREATED, taskId, "tenant-a")));
        assertThat(repository.findById(String.valueOf(taskId))).isPresent();
        // As in a real delete, the row is already gone, so only the document's own tenant can decide.
        taskRepository.deleteById(taskId);

        consumer.onTaskEvent(record(event(TaskEventType.DELETED, taskId, "tenant-b")));
        assertThat(repository.findById(String.valueOf(taskId))).as("forged delete refused").isPresent();

        // The matching tenant's delete works, so the refusal above came from the guard, not a failed delete.
        consumer.onTaskEvent(record(event(TaskEventType.DELETED, taskId, "tenant-a")));
        assertThat(repository.findById(String.valueOf(taskId))).as("genuine delete applied").isEmpty();
    }

    private Long persistTask(String title, String tenantId, String owner) {
        TenantContext.setTenantId(tenantId);
        try {
            Task task = new Task();
            task.setTitle(title);
            task.setDescription("from the store");
            task.setCompleted(false);
            task.setOwner(owner);
            task.setTenantId(tenantId);
            return taskRepository.save(task).getId();
        } finally {
            TenantContext.clear();
        }
    }

    private static TaskEvent event(TaskEventType type, Long taskId, String tenantId) {
        return TaskEvent.builder()
                .taskId(taskId)
                .tenantId(tenantId)
                .eventType(type)
                .timestamp("2026-07-05T10:00:00")
                .build();
    }

    private static ConsumerRecord<String, TaskEvent> record(TaskEvent event) {
        return new ConsumerRecord<>("task-events", 0, 0L, String.valueOf(event.getTaskId()), event);
    }
}
