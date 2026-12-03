package com.example.taskmanager.event;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Threat #33: the dead-letter topic keeps failed events for 7 days. The broker default is also 7 days,
 * but can be changed broker-wide, so the app enforces it on the topic: a topic whose retention drifted
 * (here 30 days) is corrected when the app's KafkaAdmin runs (spring.kafka.admin.modify-topic-configs).
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class DeadLetterTopicRetentionTest extends AbstractIntegrationTest {

    private static final String SEVEN_DAYS = String.valueOf(Duration.ofDays(7).toMillis());
    private static final ConfigResource DLT = new ConfigResource(ConfigResource.Type.TOPIC, "task-events.DLT");

    @Autowired
    private KafkaAdmin kafkaAdmin;

    @Test
    void deadLetterTopicRetentionIsEnforced() throws Exception {
        // The app's own admin config: the shared spring.embedded.kafka.brokers property can point at
        // another test context's broker when several run in one JVM.
        try (AdminClient admin = AdminClient.create(kafkaAdmin.getConfigurationProperties())) {
            assertThat(retention(admin)).isEqualTo(SEVEN_DAYS);
            // Segments roll daily so the 7 days isn't stretched by a week-long active segment.
            ConfigResource events = new ConfigResource(ConfigResource.Type.TOPIC, "task-events");
            for (ConfigResource topic : List.of(DLT, events)) {
                Config config = admin.describeConfigs(List.of(topic)).all().get().get(topic);
                assertThat(config.get(TopicConfig.SEGMENT_MS_CONFIG).value()).as("%s segment.ms", topic.name())
                        .isEqualTo(String.valueOf(Duration.ofDays(1).toMillis()));
                assertThat(config.get(TopicConfig.RETENTION_MS_CONFIG).value()).isEqualTo(SEVEN_DAYS);
            }

            admin.incrementalAlterConfigs(Map.of(DLT, List.of(new AlterConfigOp(
                    new ConfigEntry(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(30).toMillis())),
                    AlterConfigOp.OpType.SET)))).all().get();
            // Config changes apply asynchronously.
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(retention(admin)).as("drifted").isNotEqualTo(SEVEN_DAYS));

            kafkaAdmin.initialize(); // what the app does at startup

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(retention(admin)).as("corrected").isEqualTo(SEVEN_DAYS));
        }
    }

    private static String retention(AdminClient admin) throws Exception {
        return admin.describeConfigs(List.of(DLT)).all().get().get(DLT).get(TopicConfig.RETENTION_MS_CONFIG).value();
    }
}
