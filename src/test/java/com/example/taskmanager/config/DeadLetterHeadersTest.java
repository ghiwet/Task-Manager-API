package com.example.taskmanager.config;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Threat #33: dead-lettered records name the exception's and its cause's class, never a message or stack trace.
class DeadLetterHeadersTest {

    @Test
    @SuppressWarnings("unchecked")
    void deadLetterHeadersCarryOnlyTheExceptionClass() {
        KafkaTemplate<Object, Object> template = mock(KafkaTemplate.class);
        when(template.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(template.isTransactional()).thenReturn(false);
        DeadLetterPublishingRecoverer recoverer = KafkaConsumerConfig.deadLetterRecoverer(template);

        ConsumerRecord<Object, Object> failed = new ConsumerRecord<>("task-events", 0, 5L, "7", "{\"taskId\":7}");
        recoverer.accept(failed, new ListenerExecutionFailedException("listener failed",
                new IllegalStateException("Failing row contains (7, secret plan, alice)")));

        ArgumentCaptor<ProducerRecord<Object, Object>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(sent.capture());
        List<String> headerValues = new java.util.ArrayList<>();
        for (Header header : sent.getValue().headers()) {
            headerValues.add(header.key() + "=" + new String(header.value(), StandardCharsets.UTF_8));
        }
        assertThat(headerValues).noneMatch(h -> h.contains("secret plan"));
        assertThat(headerValues).noneMatch(h -> h.startsWith("kafka_dlt-exception-message"))
                .noneMatch(h -> h.startsWith("kafka_dlt-exception-stacktrace"))
                .contains("kafka_dlt-exception-fqcn=org.springframework.kafka.listener.ListenerExecutionFailedException",
                        "kafka_dlt-exception-cause-fqcn=java.lang.IllegalStateException");
        assertThat(sent.getValue().topic()).isEqualTo("task-events.DLT");
    }

    // A record failing on the dead-letter topic is dropped, not sent to an undeclared "<topic>.DLT.DLT".
    @Test
    @SuppressWarnings("unchecked")
    void failuresOnTheDeadLetterTopicAreNotDeadLetteredAgain() {
        KafkaTemplate<Object, Object> template = mock(KafkaTemplate.class);
        DeadLetterPublishingRecoverer recoverer = KafkaConsumerConfig.deadLetterRecoverer(template);

        recoverer.accept(new ConsumerRecord<>("task-events.DLT", 0, 1L, "7", "{}"), new IllegalStateException("boom"));

        verify(template, never()).send(any(ProducerRecord.class));
    }
}
