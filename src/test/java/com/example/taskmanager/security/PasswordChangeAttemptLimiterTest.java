package com.example.taskmanager.security;

import com.example.taskmanager.exception.PasswordChangeUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// With Redis down the limiter fails closed: no counter means no password change, not unlimited guesses.
class PasswordChangeAttemptLimiterTest {

    @Test
    void redisOutageRefusesPasswordChanges() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        PasswordChangeAttemptLimiter limiter = new PasswordChangeAttemptLimiter(redis, 5, 15);

        assertThatThrownBy(() -> limiter.checkNotLocked("alice")).isInstanceOf(PasswordChangeUnavailableException.class);
        assertThatThrownBy(() -> limiter.recordFailure("alice")).isInstanceOf(PasswordChangeUnavailableException.class);
    }
}
