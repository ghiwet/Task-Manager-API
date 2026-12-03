package com.example.taskmanager.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import java.time.Duration;
import java.util.Map;

@Configuration
public class KafkaConfig {

    public static final String TASK_EVENTS_TOPIC = "task-events";
    public static final String DLT_SUFFIX = ".DLT";
    // The one place the dead-letter topic is named: its NewTopic, its consumer and the recoverer's destination.
    public static final String TASK_EVENTS_DLT_TOPIC = TASK_EVENTS_TOPIC + DLT_SUFFIX;

    @Bean
    public NewTopic taskEventsTopic() {
        return TopicBuilder.name(TASK_EVENTS_TOPIC)
                .partitions(3)
                .replicas(1)
                .configs(EVENT_RETENTION)
                .build();
    }

    /**
     * Task events and dead-lettered events are kept 7 days (threat #33): long enough to replay or
     * investigate, not forever. Set on the topics, so events published before they became ids-only
     * expire within this window whatever the broker's default. Kafka deletes whole closed segments, and
     * the default segment.ms is also 7 days, so segments roll daily to keep the bound near 7 days.
     */
    static final Map<String, String> EVENT_RETENTION = Map.of(
            TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(7).toMillis()),
            TopicConfig.SEGMENT_MS_CONFIG, String.valueOf(Duration.ofDays(1).toMillis()));

    @Bean
    public NewTopic taskEventsDltTopic() {
        return TopicBuilder.name(TASK_EVENTS_DLT_TOPIC)
                .partitions(1)
                .replicas(1)
                .configs(EVENT_RETENTION)
                .build();
    }
}
