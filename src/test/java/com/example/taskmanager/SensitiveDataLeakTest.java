package com.example.taskmanager;

import com.example.taskmanager.model.Task;
import com.example.taskmanager.repository.TaskRepository;
import com.example.taskmanager.tenant.TenantContext;
import com.example.taskmanager.config.RedactingSpanExporter;
import io.micrometer.observation.Observation;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.micrometer.observation.ObservationHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Threat #35: task content must not reach logs or spans, which live outside row-level security. A
 * task with unique secret text goes through the whole pipeline (create, update, search, outbox relay,
 * Kafka consumers), and a database error carrying it in its message is raised; then neither the
 * captured output nor any recorded observation key value or error contains the secret. The capture is shown to work: JDBC and HTTP observations are recorded.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfig.class, SensitiveDataLeakTest.ObservationCapture.class})
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false",
        "outbox.relay.poll-interval-ms=200"
})
@ExtendWith(OutputCaptureExtension.class)
class SensitiveDataLeakTest extends AbstractIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class ObservationCapture {
        static final List<String> recorded = new CopyOnWriteArrayList<>();
        static final List<String> names = new CopyOnWriteArrayList<>();
        static final List<Throwable> errors = new CopyOnWriteArrayList<>();

        @Bean
        ObservationHandler<Observation.Context> capturingHandler() {
            return new ObservationHandler<>() {
                @Override
                public void onStop(Observation.Context context) {
                    names.add(context.getName());
                    recorded.add(context.getName() + " " + context.getContextualName());
                    if (context.getError() != null) {
                        recorded.add("error=" + context.getError());
                        errors.add(context.getError());
                    }
                    context.getAllKeyValues().forEach(kv -> recorded.add(kv.getKey() + "=" + kv.getValue()));
                }

                @Override
                public boolean supportsContext(Observation.Context context) {
                    return true;
                }
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private ObjectProvider<SpanExporter> spanExporters;

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void taskContentNeverReachesLogsOrSpans(CapturedOutput output) throws Exception {
        String secret = "LEAKCHECK-" + UUID.randomUUID();

        String created = mockMvc.perform(post("/api/v1/tasks").with(alice()).contentType("application/json")
                        .content("{\"title\":\"" + secret + "-title\",\"description\":\"" + secret + "-desc\",\"completed\":false}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = json.readTree(created).path("id").asLong();

        mockMvc.perform(put("/api/v1/tasks/" + id).with(alice()).contentType("application/json")
                        .content("{\"title\":\"" + secret + "-title\",\"description\":\"" + secret + "-update\",\"completed\":true}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/tasks/search").param("q", secret + "-query").with(alice()))
                .andExpect(status().isOk());

        // A database error whose detail would quote the row (V11's CHECK on an over-long description);
        // logServerErrorDetail=false keeps the detail out of the exception and its logs.
        TenantContext.setTenantId("tenant-leak");
        try {
            Task tooLong = new Task();
            tooLong.setTitle(secret + "-row");
            tooLong.setDescription(secret + "x".repeat(5000));
            tooLong.setOwner("alice");
            tooLong.setTenantId("tenant-leak");
            assertThatThrownBy(() -> taskRepository.saveAndFlush(tooLong))
                    .hasStackTraceContaining("chk_tasks_description_length")
                    .satisfies(ex -> assertThat(stackTrace(ex)).doesNotContain(secret));
        } finally {
            TenantContext.clear();
        }

        // The relay published both events and the notification consumer handled them.
        await().atMost(Duration.ofSeconds(20)).until(() ->
                output.getOut().contains("Task " + id + " was created") && output.getOut().contains("Task " + id + " has been completed"));

        assertThat(output.getAll()).as("logs").doesNotContain(secret);
        assertThat(ObservationCapture.recorded).as("observation key values").noneMatch(v -> v.contains(secret));
        assertThat(ObservationCapture.names).as("capture works").anyMatch(n -> n.startsWith("jdbc"))
                .contains("http.server.requests");
        assertThat(ObservationCapture.errors).as("the failing statement's error was observed").isNotEmpty();
        // Exceptions on spans are redacted at export: every span exporter is wrapped.
        assertThat(spanExporters.stream().toList()).isNotEmpty().allMatch(e -> e instanceof RedactingSpanExporter);
    }

    private static String stackTrace(Throwable ex) {
        java.io.StringWriter out = new java.io.StringWriter();
        ex.printStackTrace(new java.io.PrintWriter(out));
        return out.toString();
    }

    private static RequestPostProcessor alice() {
        return jwt().jwt(j -> j.subject("alice").claim("preferred_username", "alice").claim("tenant_id", "tenant-leak"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }
}
