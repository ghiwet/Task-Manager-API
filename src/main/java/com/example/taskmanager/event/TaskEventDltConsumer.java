package com.example.taskmanager.event;

import com.example.taskmanager.config.KafkaConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class TaskEventDltConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskEventDltConsumer.class);

    private final MeterRegistry meterRegistry;

    public TaskEventDltConsumer(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @KafkaListener(
            topics = KafkaConfig.TASK_EVENTS_DLT_TOPIC,
            groupId = "${spring.kafka.consumer.group-id}-dlt"
    )
    public void handleDltEvent(ConsumerRecord<String, TaskEvent> record) {
        meterRegistry.counter("kafka.events.dlt.total").increment();
        // Ids only, never the record value (threat #35); the dead-letter topic keeps it for 7 days.
        TaskEvent event = record.value();
        log.error("DLT - Failed to process task event: key={}, type={}, taskId={}, partition={}, offset={}",
                record.key(),
                event != null ? event.getEventType() : null,
                event != null ? event.getTaskId() : null,
                record.partition(),
                record.offset());
    }
}
