package com.example.taskmanager.security;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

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
 *
 * <p>One request trims (a bounded heap picks the fullest buckets, O(n log k), no full sort) back down to
 * a tenth under the cap, leaving headroom before the next trim. Others that find the map full go ahead
 * without waiting, so under a flood the map can pass the cap by what arrives during one trim; at
 * {@code HARD_LIMIT} (a tenth over, plus the requests already past that check) new keys wait instead.
 */
@Component
public class LocalRateLimiter {

    static final int MAX_BUCKETS = 10_000;
    static final int HARD_LIMIT = MAX_BUCKETS + MAX_BUCKETS / 10;

    private record Limited(Bucket bucket, int capacity) {
        double fillRatio() {
            return (double) bucket.getAvailableTokens() / capacity;
        }
    }

    private final ConcurrentHashMap<String, Limited> buckets = new ConcurrentHashMap<>();
    private final ReentrantLock trimming;

    public LocalRateLimiter() {
        this(new ReentrantLock());
    }

    // Test seam: a test holds the lock to stand in for a trim that can't keep up.
    LocalRateLimiter(ReentrantLock trimming) {
        this.trimming = trimming;
    }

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

    private void trim() {
        if (buckets.size() >= HARD_LIMIT) {
            trimming.lock(); // the flood outran the trims: wait rather than grow further
        } else if (!trimming.tryLock()) {
            return; // another request is trimming; don't wait for it
        }
        try {
            if (buckets.size() < MAX_BUCKETS) {
                return; // already trimmed
            }
            // Snapshot each fill ratio once: they change under concurrent requests, and a heap key that
            // moves while the heap is built breaks its ordering.
            record Candidate(String key, Limited value, double fill) {
            }
            // Down to a tenth under the cap, however far a flood pushed it over.
            int drop = buckets.size() - (MAX_BUCKETS - MAX_BUCKETS / 10);
            PriorityQueue<Candidate> fullest = new PriorityQueue<>(drop + 1, Comparator.comparingDouble(Candidate::fill));
            buckets.forEach((key, value) -> {
                fullest.add(new Candidate(key, value, value.fillRatio()));
                if (fullest.size() > drop) {
                    fullest.poll(); // keep the `drop` fullest: evict the emptiest seen so far
                }
            });
            fullest.forEach(c -> buckets.remove(c.key(), c.value()));
        } finally {
            trimming.unlock();
        }
    }

    int size() {
        return buckets.size();
    }
}
