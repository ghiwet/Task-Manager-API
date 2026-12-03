package com.example.taskmanager.config;

import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

/** Wraps every SpanExporter bean (Boot's OTLP exporter) in a {@link RedactingSpanExporter} (threat #35). */
@Component
public class RedactingSpanExporterPostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof SpanExporter exporter && !(bean instanceof RedactingSpanExporter)) {
            return new RedactingSpanExporter(exporter);
        }
        return bean;
    }
}
