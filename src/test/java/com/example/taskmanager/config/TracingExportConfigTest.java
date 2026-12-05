package com.example.taskmanager.config;

import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Helm chart deploys no trace collector, so by default it turns OTLP export off instead of pointing
 * the app at a host that doesn't exist (every export failed with UnknownHostException on kind). Setting
 * {@code config.otlpTracingEndpoint} turns it back on.
 */
class TracingExportConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OtlpTracingAutoConfiguration.class));

    @Test
    void exportPropertyTheChartSetsDisablesTheOtlpExporter() {
        runner.withPropertyValues("management.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces")
                .run(ctx -> assertThat(ctx).hasSingleBean(OtlpHttpSpanExporter.class));
        runner.withPropertyValues("management.tracing.export.otlp.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(OtlpHttpSpanExporter.class));
    }

    @Test
    void chartDisablesExportUnlessAnEndpointIsSet() throws Exception {
        String byDefault = helmTemplate();
        assertThat(byDefault).contains("MANAGEMENT_TRACING_EXPORT_OTLP_ENABLED: \"false\"")
                .doesNotContain("MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT");

        String withEndpoint = helmTemplate("--set", "config.otlpTracingEndpoint=http://collector:4318/v1/traces");
        assertThat(withEndpoint).contains("MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT: \"http://collector:4318/v1/traces\"")
                .doesNotContain("MANAGEMENT_TRACING_EXPORT_OTLP_ENABLED");
    }

    // helm is preinstalled on GitHub's ubuntu runners; locally it's skipped without helm, never in CI.
    private static String helmTemplate(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("helm", "template", "t", "helm/task-manager", "--set", "secrets.create=false"));
        cmd.addAll(List.of(args));
        Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (IOException e) {
            if (System.getenv("CI") != null) {
                throw new AssertionError("helm is required in CI to render the chart", e);
            }
            assumeTrue(false, "helm not installed");
            throw e;
        }
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as("helm template finished").isTrue();
        assertThat(p.exitValue()).as("helm template %s", String.join(" ", args)).isZero();
        return out;
    }
}
