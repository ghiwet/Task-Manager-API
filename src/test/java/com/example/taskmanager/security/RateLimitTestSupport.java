package com.example.taskmanager.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that count requests up to a 429 need every request on the same Redis bucket. A request served
 * from a per-instance fallback bucket (Redis failing, or still connecting after the bounded wait) splits
 * the count, and the 429 never comes. Snapshot before counting, check before asserting the 429, so such a
 * run fails with its real cause instead of a puzzling 200.
 */
final class RateLimitTestSupport {

    private RateLimitTestSupport() {
    }

    record Snapshot(double fallbacks, double errors) {
    }

    static Snapshot snapshot(MeterRegistry registry) {
        return new Snapshot(sum(registry, "rate.limit.fallback.total"), sum(registry, "rate.limit.backend.error.total"));
    }

    static void assertStayedOnSharedBuckets(MeterRegistry registry, Snapshot before) {
        Gauge degraded = registry.find("rate.limit.backend.degraded").gauge();
        assertThat(degraded).as("rate.limit.backend.degraded gauge").isNotNull();
        Snapshot after = snapshot(registry);
        assertThat(after.fallbacks()).as("requests served from fallback buckets during the test (Redis failing or connecting)")
                .isEqualTo(before.fallbacks());
        assertThat(after.errors()).as("Redis errors during the test").isEqualTo(before.errors());
        assertThat(degraded.value()).as("rate limiter degraded").isZero();
    }

    // Counters exist only once incremented, so a missing one counts as zero.
    private static double sum(MeterRegistry registry, String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }
}
