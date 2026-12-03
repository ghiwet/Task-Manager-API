package com.example.taskmanager.config;

import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;

@Configuration
public class KafkaConsumerConfig {

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> kafkaTemplate) {
        return new DefaultErrorHandler(deadLetterRecoverer(kafkaTemplate), new FixedBackOff(1000L, 3));
    }

    /**
     * Dead-letters failed records to {@code <topic>.DLT} ({@link KafkaConfig#TASK_EVENTS_DLT_TOPIC}), which {@code TaskEventDltConsumer} reads
     * and {@code KafkaConfig} gives a retention (this Spring Kafka's default is {@code <topic>-dlt}),
     * letting Kafka pick the partition since the dead-letter topic has one. Only the exception's class
     * name is added as a header (threat #33): by default the recoverer also adds the exception message
     * and stack trace, which can carry SQL, task text or other user content into the dead-letter topic
     * and kafka-ui.
     */
    static DeadLetterPublishingRecoverer deadLetterRecoverer(KafkaTemplate<Object, Object> kafkaTemplate) {
        // A record that fails on a dead-letter topic itself is dropped (null destination) rather than sent to
        // "<topic>.DLT.DLT", which nothing declares or reads.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> record.topic().endsWith(KafkaConfig.DLT_SUFFIX)
                        ? null
                        : new TopicPartition(record.topic() + KafkaConfig.DLT_SUFFIX, -1));
        recoverer.setExceptionHeadersCreator((headers, exception, isKey, names) -> {
            DeadLetterPublishingRecoverer.HeaderNames.ExceptionInfo info = names.getExceptionInfo();
            headers.add(new RecordHeader(isKey ? info.getKeyExceptionFqcn() : info.getExceptionFqcn(),
                    exception.getClass().getName().getBytes(StandardCharsets.UTF_8)));
            // The cause says what actually failed (the outer exception is the listener wrapper).
            Throwable cause = exception.getCause();
            if (cause != null && !isKey) {
                headers.add(new RecordHeader(info.getExceptionCauseFqcn(),
                        cause.getClass().getName().getBytes(StandardCharsets.UTF_8)));
            }
        });
        return recoverer;
    }
}
