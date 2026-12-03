package com.example.taskmanager.config;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

// Threat #35: content-bearing span attributes are stripped; ids and shapes are kept.
class SensitiveObservationFilterTest {

    private final SensitiveObservationFilter filter = new SensitiveObservationFilter();

    // Low-cardinality keys are metric tags: only exact known keys are removed there, never by the name rule.
    @Test
    void lowCardinalityTagsAreOnlyRemovedWhenExactlyKnown() {
        Observation.Context context = new Observation.Context();
        context.addLowCardinalityKeyValue(KeyValue.of("messaging.messages", "batch"));
        context.addLowCardinalityKeyValue(KeyValue.of("db.vector.query.content", "question"));

        filter.map(context);

        assertThat(context.getLowCardinalityKeyValue("messaging.messages")).isNotNull();
        assertThat(context.getLowCardinalityKeyValue("db.vector.query.content")).isNull();
    }

    @Test
    void stripsVectorStoreQueryTextAndFilter() {
        Observation.Context context = new Observation.Context();
        context.addHighCardinalityKeyValue(KeyValue.of("db.vector.query.content", "what did I plan for the merger?"));
        context.addHighCardinalityKeyValue(KeyValue.of("db.vector.query.filter", "owner == 'alice'"));
        context.addLowCardinalityKeyValue(KeyValue.of("db.vector.query.top_k", "4"));

        filter.map(context);

        assertThat(context.getHighCardinalityKeyValues().stream().map(KeyValue::getKey)).isEmpty();
        assertThat(context.getLowCardinalityKeyValue("db.vector.query.top_k")).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.vector.query.content", "db.vector.query.response.documents", "spring.ai.model.embedding.text",
            "gen_ai.prompt", "gen_ai.completion", "jdbc.params[0]", "db.query.parameters", "chat.messages",
            "gen_ai.prompt-text", "jdbc.queryParams", "spring.ai.chat.client.userText", "promptContent"})
    void contentKeysAreSensitive(String key) {
        assertThat(SensitiveObservationFilter.isSensitive(key)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.statement", "jdbc.query[0]", "http.url", "messaging.kafka.message.offset",
            "messaging.destination.name", "gen_ai.request.model", "db.vector.query.top_k", "uri", "outcome",
            "http.request.header.content-type", "http.response.content.length", "messaging.batch.messages.count"})
    void idsAndShapesAreKept(String key) {
        assertThat(SensitiveObservationFilter.isSensitive(key)).isFalse();
    }
}
