package com.example.taskmanager.security;

import com.example.taskmanager.exception.PasswordChangeLockedException;
import com.example.taskmanager.exception.PasswordChangeUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * Limits self-service password-change attempts per account (threat #12), so a stolen token can't be
 * used to guess the current password. Each attempt is counted <em>before</em> the password is
 * checked, in one atomic Redis script that also starts the window, so parallel guesses can't slip
 * past the limit and the counter always expires. A correct current password resets it. Counters live in
 * Redis so the limit holds across replicas. Unlike request rate limiting this fails closed: with
 * Redis down, password changes are refused rather than unlimited.
 */
@Component
public class PasswordChangeAttemptLimiter {

    private static final Logger log = LoggerFactory.getLogger(PasswordChangeAttemptLimiter.class);
    private static final String KEY_PREFIX = "password-change-attempts:";
    private static final RedisScript<Long> COUNT_ATTEMPT = RedisScript.of("""
            local attempts = redis.call('INCR', KEYS[1])
            if attempts == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return attempts
            """, Long.class);

    private final StringRedisTemplate redis;
    private final int maxAttempts;
    private final Duration window;

    public PasswordChangeAttemptLimiter(StringRedisTemplate redis,
                                        @Value("${security.password-change.max-attempts:5}") int maxAttempts,
                                        @Value("${security.password-change.window-minutes:15}") long windowMinutes) {
        this.redis = redis;
        this.maxAttempts = maxAttempts;
        this.window = Duration.ofMinutes(windowMinutes);
    }

    /** Reserves one attempt; throws once the account has used up its window. */
    public void acquireAttempt(String username) {
        Long attempts = call(() -> redis.execute(COUNT_ATTEMPT, List.of(KEY_PREFIX + username),
                String.valueOf(window.toMillis())));
        if (attempts == null || attempts > maxAttempts) {
            throw new PasswordChangeLockedException();
        }
    }

    /** Best effort: the change already succeeded, and a stale counter expires with its window. */
    public void reset(String username) {
        try {
            redis.delete(KEY_PREFIX + username);
        } catch (DataAccessException ex) {
            log.warn("Could not reset password-change attempts for {} ({})", username, ex.getClass().getName());
        }
    }

    private static <T> T call(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException ex) {
            throw new PasswordChangeUnavailableException(ex);
        }
    }
}
