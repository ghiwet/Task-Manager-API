package com.example.taskmanager.config;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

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
        assertThat(SensitiveObservationFilter.classify(key)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.statement", "jdbc.query[0]", "http.url", "messaging.kafka.message.offset",
            "messaging.destination.name", "gen_ai.request.model", "db.vector.query.top_k", "uri", "outcome",
            "http.request.header.content-type", "http.response.content.length", "messaging.batch.messages.count"})
    void idsAndShapesAreKept(String key) {
        assertThat(SensitiveObservationFilter.classify(key)).isFalse();
    }

    // A cached decision is the same as a fresh one (the second call is served from the cache).
    @Test
    void cachedDecisionsMatchFreshOnes() {
        SensitiveObservationFilter filter = new SensitiveObservationFilter();
        for (String key : List.of("db.vector.query.content", "jdbc.params[0]", "http.content.type", "messaging.kafka.message.offset")) {
            boolean fresh = filter.isSensitive(key);
            assertThat(filter.cachedKeys()).as("%s cached", key).isPositive();
            assertThat(filter.isSensitive(key)).as(key).isEqualTo(fresh);
        }
        assertThat(filter.isSensitive("jdbc.params[0]")).isTrue();
        assertThat(filter.isSensitive("http.content.type")).isFalse();
    }

    // Decisions are memoised per key name, but a flood of distinct names can't grow the cache unbounded.
    @Test
    void decisionCacheIsBoundedAndConsistent() {
        SensitiveObservationFilter filter = new SensitiveObservationFilter();
        for (int i = 0; i < SensitiveObservationFilter.MAX_CACHED_KEYS * 2; i++) {
            filter.isSensitive("custom.key." + letters(i)); // digit-free, so cacheable
        }
        assertThat(filter.cachedKeys()).isLessThanOrEqualTo(SensitiveObservationFilter.MAX_CACHED_KEYS);
        // A full cache starts over, so keys in current use are cached again rather than never.
        assertThat(filter.isSensitive("http.url")).isFalse();
        assertThat(filter.isCached("http.url")).as("cached after the cap was reached").isTrue();
        // Past the cap keys are still classified correctly.
        assertThat(filter.isSensitive("uncached.prompt.value")).isTrue();
        assertThat(filter.isSensitive("uncached.content.type")).isFalse();
        assertThat(filter.isSensitive("db.vector.query.content")).isTrue();
        assertThat(filter.isSensitive("db.vector.query.content")).isTrue();
    }

    // Indexed key names are classified every time but never cached, so they can't churn the cache.
    @Test
    void indexedKeysAreNotCached() {
        SensitiveObservationFilter filter = new SensitiveObservationFilter();
        assertThat(filter.isSensitive("jdbc.params[3]")).isTrue();
        assertThat(filter.isSensitive("http.client.requests.2")).isFalse();
        assertThat(filter.cachedKeys()).isZero();
    }

    // 0 -> "a", 25 -> "z", 26 -> "ba": distinct names without digits.
    private static String letters(int n) {
        StringBuilder out = new StringBuilder();
        do {
            out.insert(0, (char) ('a' + n % 26));
            n /= 26;
        } while (n > 0);
        return out.toString();
    }
}
