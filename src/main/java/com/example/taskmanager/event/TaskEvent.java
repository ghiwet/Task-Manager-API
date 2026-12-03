package com.example.taskmanager.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A task change, carrying ids only (threats #33, #35): never the title, description or owner. Events
 * sit in the outbox, the Kafka topic, its dead-letter topic and kafka-ui, none of which has row-level
 * security, so consumers reload the task from the database (tenant-scoped) when they need its content.
 * Events staged or published before this change still carry text; unknown fields are ignored
 * explicitly so they deserialize with any mapper, not only those (like Spring Kafka's) that ignore
 * unknown properties by default.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class TaskEvent {
    private Long taskId;
    private String tenantId;
    private TaskEventType eventType;
    private String timestamp;
}
