package com.example.taskmanager.security;

import com.example.taskmanager.exception.PasswordChangeUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// With Redis down the limiter fails closed: no counter means no password change, not unlimited guesses.
class PasswordChangeAttemptLimiterTest {

    @Test
    @SuppressWarnings("unchecked")
    void redisOutageRefusesPasswordChangesButNotTheResetAfterOne() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("down"));
        when(redis.delete(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        PasswordChangeAttemptLimiter limiter = new PasswordChangeAttemptLimiter(redis, 5, 15);

        assertThatThrownBy(() -> limiter.acquireAttempt("alice")).isInstanceOf(PasswordChangeUnavailableException.class);
        assertThatCode(() -> limiter.reset("alice")).doesNotThrowAnyException();
    }
}
