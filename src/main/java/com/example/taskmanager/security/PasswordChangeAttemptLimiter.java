package com.example.taskmanager.security;

import com.example.taskmanager.exception.PasswordChangeLockedException;
import com.example.taskmanager.exception.PasswordChangeUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Counts wrong current passwords on self-service password changes per account (threat #12), so a
 * stolen token can't be used to guess the current password: after {@code max-failures} misses the
 * account's changes are locked until the window expires. Counters live in Redis so the limit holds
 * across replicas. Unlike request rate limiting this fails closed: with Redis down, password changes
 * are refused rather than unlimited.
 */
@Component
public class PasswordChangeAttemptLimiter {

    private static final String KEY_PREFIX = "password-change-failures:";

    private final StringRedisTemplate redis;
    private final int maxFailures;
    private final Duration lockout;

    public PasswordChangeAttemptLimiter(StringRedisTemplate redis,
                                        @Value("${security.password-change.max-failures:5}") int maxFailures,
                                        @Value("${security.password-change.lockout-minutes:15}") long lockoutMinutes) {
        this.redis = redis;
        this.maxFailures = maxFailures;
        this.lockout = Duration.ofMinutes(lockoutMinutes);
    }

    /** Throws if the account is locked; checked before the password, so locked guesses learn nothing. */
    public void checkNotLocked(String username) {
        String failures = call(() -> redis.opsForValue().get(KEY_PREFIX + username));
        if (failures != null && Long.parseLong(failures) >= maxFailures) {
            throw new PasswordChangeLockedException();
        }
    }

    public void recordFailure(String username) {
        String key = KEY_PREFIX + username;
        call(() -> {
            // Create with the window's TTL first; INCR keeps it, so the counter always expires.
            redis.opsForValue().setIfAbsent(key, "0", lockout);
            return redis.opsForValue().increment(key);
        });
    }

    public void reset(String username) {
        call(() -> redis.delete(KEY_PREFIX + username));
    }

    private static <T> T call(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException ex) {
            throw new PasswordChangeUnavailableException(ex);
        }
    }
}
