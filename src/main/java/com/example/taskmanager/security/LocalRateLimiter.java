package com.example.taskmanager.security;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory fallback for {@link RateLimiterBackend} when Redis can't be used (down, timing out, or
 * refusing the app's credential), so the API is never unlimited (threat #15). Buckets have the same
 * shape as the Redis ones ({@link RateLimiterBackend#perMinute}) but are per instance, so N replicas
 * allow up to N times the limit; that's the accepted cost of staying up. Cleared when Redis recovers.
 *
 * <p>Lock-free for lookups. The map is capped near {@code MAX_BUCKETS}: past it, the tenth of buckets
 * with the most tokens left is dropped. A dropped bucket comes back full, so dropping the fullest
 * resets the least, and throttled callers (empty buckets) are kept, so flooding the map with new keys
 * doesn't lift anyone's limit. Anonymous IPv6 callers are keyed per /64 (see {@link RateLimitFilter}).
 */
@Component
public class LocalRateLimiter {

    static final int MAX_BUCKETS = 10_000;

    private record Limited(Bucket bucket, int capacity) {
        double fillRatio() {
            return (double) bucket.getAvailableTokens() / capacity;
        }
    }

    private final ConcurrentHashMap<String, Limited> buckets = new ConcurrentHashMap<>();

    /** Consumes one token for {@code key} at {@code tokensPerMinute}, mirroring the Redis buckets. */
    public ConsumptionProbe tryConsume(String key, int tokensPerMinute) {
        // The limit is part of the key: one caller can have buckets with different limits.
        String bucketKey = key + "|" + tokensPerMinute;
        Limited limited = buckets.get(bucketKey);
        if (limited == null) {
            if (buckets.size() >= MAX_BUCKETS) {
                trim();
            }
            limited = buckets.computeIfAbsent(bucketKey, k -> new Limited(
                    Bucket.builder().addLimit(RateLimiterBackend.perMinute(tokensPerMinute)).build(), tokensPerMinute));
        }
        return limited.bucket().tryConsumeAndReturnRemaining(1);
    }

    /** Drops all buckets, e.g. once Redis is back and they're no longer used. */
    public void clear() {
        buckets.clear();
    }

    private synchronized void trim() {
        if (buckets.size() < MAX_BUCKETS) {
            return; // another thread already trimmed
        }
        // Snapshot the fill ratios: they change under concurrent requests, and a sort key that moves
        // mid-sort breaks the comparator's contract.
        record Candidate(String key, Limited value, double fill) {
        }
        List<Candidate> candidates = new ArrayList<>(buckets.size());
        buckets.forEach((key, value) -> candidates.add(new Candidate(key, value, value.fillRatio())));
        candidates.sort(Comparator.comparingDouble(Candidate::fill).reversed());
        candidates.subList(0, Math.min(MAX_BUCKETS / 10, candidates.size()))
                .forEach(c -> buckets.remove(c.key(), c.value()));
    }

    int size() {
        return buckets.size();
    }
}
