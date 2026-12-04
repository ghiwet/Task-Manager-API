package com.example.taskmanager.config;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Strips user content from observations before any handler sees them (threat #35): spans go to
 * Tempo, outside row-level security.
 *
 * <ul>
 *   <li>Key values: Spring AI's vector-store observations record the user's question and the owner
 *       filter, and could record the returned documents; JDBC observations could record bind values.
 *       Prompt and completion logging is already off (and pinned in application.properties); a
 *       name-based rule also catches any future key that says it holds content.</li>
 * </ul>
 *
 * <p>Errors are not handled here: the tracer records them on the span as soon as they happen
 * (TracingObservationHandler.onError), before filters run, so {@link RedactingSpanExporter} strips
 * their message and stack trace at export instead.
 */
@Component
public class SensitiveObservationFilter implements ObservationFilter {

    static final Set<String> SENSITIVE_KEYS = Set.of(
            "db.vector.query.content",
            "db.vector.query.filter",
            "db.vector.query.response.documents",
            "spring.ai.model.embedding.text");

    // Matched against the key split into lower-case segments (on '.', '_', '-', '[' and camelCase), so a
    // whole segment that says it holds content is caught: "jdbc.params[0]", "queryParams", "user-text".
    // Ids like "messaging.kafka.message.offset" are kept.
    private static final Pattern SENSITIVE_SEGMENT =
            Pattern.compile("prompts?|completions?|content|text|messages|params|parameters");
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern SEPARATORS = Pattern.compile("[._\\-\\[\\]]+");
    // "content-type", "content.length", "text.encoding": metadata about content, not content.
    private static final Pattern CONTENT_METADATA = Pattern.compile("type|length|encoding|size|count");

    // Key names come from instrumentation, so there are few. Keys with digits or brackets (indexed names
    // like "params[3]") aren't cached, so they can't churn it; past the cap the cache starts over, so the
    // keys in current use are cached again rather than never.
    static final int MAX_CACHED_KEYS = 1024;
    private static final Pattern INDEXED = Pattern.compile("[0-9\\[\\]]");
    private final Map<String, Boolean> decisions = new ConcurrentHashMap<>();

    @Override
    public Observation.Context map(Observation.Context context) {
        // Content is high-cardinality by nature. Low-cardinality keys become metric tags, so only the exact
        // known keys are removed there; the name rule could otherwise drop tags like "content.type".
        removeSensitive(context.getHighCardinalityKeyValues(), this::isSensitive,
                context::removeHighCardinalityKeyValue);
        removeSensitive(context.getLowCardinalityKeyValues(), SENSITIVE_KEYS::contains,
                context::removeLowCardinalityKeyValue);
        return context;
    }

    boolean isSensitive(String key) {
        Boolean cached = decisions.get(key);
        if (cached != null) {
            return cached;
        }
        boolean sensitive = classify(key);
        if (INDEXED.matcher(key).find()) {
            return sensitive;
        }
        if (decisions.size() >= MAX_CACHED_KEYS) {
            decisions.clear(); // racing threads may each add one before this; it's a cap, not exact
        }
        decisions.putIfAbsent(key, sensitive);
        return sensitive;
    }

    int cachedKeys() {
        return decisions.size();
    }

    boolean isCached(String key) {
        return decisions.containsKey(key);
    }

    static boolean classify(String key) {
        if (SENSITIVE_KEYS.contains(key)) {
            return true;
        }
        String[] segments = SEPARATORS.split(CAMEL_BOUNDARY.matcher(key).replaceAll(".").toLowerCase(Locale.ROOT));
        for (int i = 0; i < segments.length; i++) {
            boolean metadata = i + 1 < segments.length && CONTENT_METADATA.matcher(segments[i + 1]).matches();
            if (SENSITIVE_SEGMENT.matcher(segments[i]).matches() && !metadata) {
                return true;
            }
        }
        return false;
    }

    private static void removeSensitive(Iterable<KeyValue> keyValues, Predicate<String> sensitive, Consumer<String> remove) {
        List<String> matched = null;
        for (KeyValue kv : keyValues) {
            if (sensitive.test(kv.getKey())) {
                if (matched == null) {
                    matched = new ArrayList<>();
                }
                matched.add(kv.getKey());
            }
        }
        if (matched != null) {
            matched.forEach(remove);
        }
    }
}
