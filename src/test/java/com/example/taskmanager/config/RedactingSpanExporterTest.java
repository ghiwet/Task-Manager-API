package com.example.taskmanager.config;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #35: the tracer records an error's message and stack trace on the span as soon as it
 * happens, so the exporter strips them. A real SDK tracer records an exception and an error status
 * carrying a secret; what reaches the delegate exporter keeps only the exception type.
 */
class RedactingSpanExporterTest {

    @Test
    void exceptionsLeaveAsTheirTypeOnly() {
        List<SpanData> exported = new CopyOnWriteArrayList<>();
        SpanExporter capturing = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                exported.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new RedactingSpanExporter(capturing))).build()) {
            Span span = provider.get("test").spanBuilder("insert task").startSpan();
            span.recordException(new IllegalStateException("Failing row contains (7, secret plan, alice)"));
            span.setStatus(StatusCode.ERROR, "secret plan");
            span.addEvent("retry");
            span.end();
        }

        SpanData span = exported.getFirst();
        assertThat(span.toString()).doesNotContain("secret plan");
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(span.getStatus().getDescription()).isEmpty();
        EventData exception = span.getEvents().stream().filter(e -> e.getName().equals("exception")).findFirst().orElseThrow();
        assertThat(exception.getAttributes().asMap()).hasSize(1);
        assertThat(exception.getAttributes().get(RedactingSpanExporter.EXCEPTION_TYPE)).isEqualTo("java.lang.IllegalStateException");
        assertThat(span.getEvents()).extracting(EventData::getName).contains("retry");
    }
}
