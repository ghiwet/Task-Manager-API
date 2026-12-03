package com.example.taskmanager.event;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #33: a task event the listeners can't process ends up, after the retries, on
 * task-events.DLT (the topic the DLT consumer reads and the retention applies to, not this Spring
 * Kafka's default "-dlt" name), carrying the exception's class but not its message or stack trace.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class DeadLetterFlowTest extends AbstractIntegrationTest {

    @Autowired
    private KafkaTemplate<String, TaskEvent> kafkaTemplate;

    @Autowired
    private EmbeddedKafkaBroker broker;

    @Test
    void poisonEventIsDeadLetteredWithoutExceptionText() throws Exception {
        // No event type: every listener fails on it.
        kafkaTemplate.send("task-events", "4242", TaskEvent.builder().taskId(4242L).tenantId("tenant-a").build()).get();

        Map<String, Object> props = KafkaTestUtils.consumerProps(broker, "dlt-flow-check", false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, byte[]> consumer = new DefaultKafkaConsumerFactory<>(props,
                new StringDeserializer(), new ByteArrayDeserializer()).createConsumer()) {
            consumer.subscribe(List.of("task-events.DLT"));
            // Each listener group dead-letters it after its retries; any one copy is enough.
            ConsumerRecord<String, byte[]> dead = null;
            long deadline = System.currentTimeMillis() + 30_000;
            while (dead == null && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, byte[]> record : consumer.poll(Duration.ofMillis(500))) {
                    dead = record;
                    break;
                }
            }
            assertThat(dead).as("dead-lettered to task-events.DLT").isNotNull();

            assertThat(dead.key()).isEqualTo("4242");
            List<String> headerKeys = new ArrayList<>();
            for (Header header : dead.headers()) {
                headerKeys.add(header.key());
            }
            assertThat(headerKeys).contains("kafka_dlt-exception-fqcn")
                    .doesNotContain("kafka_dlt-exception-message", "kafka_dlt-exception-stacktrace");
        }
    }
}
