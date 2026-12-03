package com.example.taskmanager.event;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

// Threats #33, #35: events carry ids only, and events staged before that (with text) still deserialize.
class TaskEventTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void serializedEventsCarryIdsOnly() {
        String serialized = json.writeValueAsString(TaskEvent.builder()
                .taskId(7L).tenantId("tenant-a").eventType(TaskEventType.CREATED).timestamp("2026-12-03T10:00:00").build());

        assertThat(json.readTree(serialized).propertyNames())
                .containsExactlyInAnyOrder("taskId", "tenantId", "eventType", "timestamp");
    }

    @Test
    void legacyEventsWithTextStillDeserialize() {
        String legacy = "{\"taskId\":7,\"title\":\"secret plan\",\"description\":\"d\",\"completed\":false,"
                + "\"owner\":\"alice\",\"tenantId\":\"tenant-a\",\"eventType\":\"UPDATED\",\"timestamp\":\"t\"}";

        TaskEvent event = json.readValue(legacy, TaskEvent.class);

        assertThat(event.getTaskId()).isEqualTo(7L);
        assertThat(event.getEventType()).isEqualTo(TaskEventType.UPDATED);
        assertThat(event.toString()).doesNotContain("secret plan");
    }
}
