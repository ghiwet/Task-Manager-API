package com.example.taskmanager.event;

import com.example.taskmanager.config.KafkaConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class TaskNotificationConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskNotificationConsumer.class);

    private final MeterRegistry meterRegistry;

    public TaskNotificationConsumer(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @KafkaListener(
            topics = KafkaConfig.TASK_EVENTS_TOPIC,
            groupId = "${spring.kafka.consumer.group-id}"
    )
    public void handleTaskEvent(ConsumerRecord<String, TaskEvent> record) {
        TaskEvent event = record.value();
        meterRegistry.counter("kafka.events.consumed.total", "type", event.getEventType().name()).increment();

        // Ids only: task content never goes to the logs (threat #35).
        log.info("Received task event: type={}, taskId={}, partition={}, offset={}",
                event.getEventType(), event.getTaskId(), record.partition(), record.offset());

        switch (event.getEventType()) {
            case CREATED -> log.info("[NOTIFICATION] Task {} was created", event.getTaskId());
            case UPDATED -> log.info("[NOTIFICATION] Task {} was updated", event.getTaskId());
            case COMPLETED -> log.info("[NOTIFICATION] Task {} has been completed", event.getTaskId());
            case DELETED -> log.info("[NOTIFICATION] Task {} was deleted", event.getTaskId());
        }
    }
}
