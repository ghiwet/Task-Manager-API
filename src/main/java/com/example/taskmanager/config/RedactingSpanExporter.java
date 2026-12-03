package com.example.taskmanager.config;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;
import java.util.List;

/**
 * Wraps the application's span exporters so exceptions leave the process as their type only (threat
 * #35). The tracer records an error's message and stack trace on the span as soon as the error
 * happens (TracingObservationHandler.onError), before any ObservationFilter runs, and messages can
 * carry data, so redaction has to happen here: exception events keep {@code exception.type} and lose
 * {@code exception.message} and {@code exception.stacktrace}, and the status description is dropped.
 */
public final class RedactingSpanExporter implements SpanExporter {

    static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");

    private final SpanExporter delegate;

    public RedactingSpanExporter(SpanExporter delegate) {
        this.delegate = delegate;
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        return delegate.export(spans.stream().map(RedactingSpanExporter::redact).toList());
    }

    static SpanData redact(SpanData span) {
        boolean hasException = span.getEvents().stream().anyMatch(e -> "exception".equals(e.getName()));
        boolean hasDescription = !span.getStatus().getDescription().isEmpty();
        if (!hasException && !hasDescription) {
            return span;
        }
        List<EventData> events = span.getEvents().stream().map(RedactingSpanExporter::redact).toList();
        StatusData status = StatusData.create(span.getStatus().getStatusCode(), "");
        return new DelegatingSpanData(span) {
            @Override
            public List<EventData> getEvents() {
                return events;
            }

            @Override
            public int getTotalRecordedEvents() {
                return events.size();
            }

            @Override
            public StatusData getStatus() {
                return status;
            }
        };
    }

    private static EventData redact(EventData event) {
        if (!"exception".equals(event.getName())) {
            return event;
        }
        String type = event.getAttributes().get(EXCEPTION_TYPE);
        Attributes kept = type != null ? Attributes.of(EXCEPTION_TYPE, type) : Attributes.empty();
        return EventData.create(event.getEpochNanos(), event.getName(), kept);
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }
}
