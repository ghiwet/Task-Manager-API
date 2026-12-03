package com.example.taskmanager.security;

import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Proves the rate limit is shared across instances via Redis: two independent RateLimiterBackends
 * (each standing in for an app replica) enforce a single limit. With the old in-memory buckets, each
 * instance had its own allowance, so N replicas allowed N× the limit — this is the bug being fixed.
 */
class RedisDistributedRateLimitTest {

    private static GenericContainer<?> redis;

    @BeforeAll
    static void startRedis() {
        redis = TestcontainersConfig.securedRedis();
        redis.start();
    }

    @AfterAll
    static void stopRedis() {
        if (redis != null) {
            redis.stop();
        }
    }

    @Test
    void limitIsSharedAcrossInstances() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.data.redis.host", redis.getHost())
                .withProperty("spring.data.redis.port", String.valueOf(redis.getMappedPort(6379)))
                .withProperty("spring.data.redis.username", TestcontainersConfig.REDIS_USER)
                .withProperty("spring.data.redis.password", TestcontainersConfig.REDIS_PASSWORD);
        RateLimiterBackend instanceA = new RateLimiterBackend(environment);
        RateLimiterBackend instanceB = new RateLimiterBackend(environment);
        try {
            String key = "user:shared-across-instances";
            int limit = 5;

            // 3 requests on instance A + 2 on instance B = 5 total, all within the shared limit.
            for (int i = 0; i < 3; i++) {
                assertThat(instanceA.tryConsume(key, limit).isConsumed()).isTrue();
            }
            for (int i = 0; i < 2; i++) {
                assertThat(instanceB.tryConsume(key, limit).isConsumed()).isTrue();
            }

            // The 6th request on either instance is rejected — the bucket in Redis is shared and empty.
            assertThat(instanceB.tryConsume(key, limit).isConsumed()).isFalse();
            assertThat(instanceA.tryConsume(key, limit).isConsumed()).isFalse();
        } finally {
            instanceA.shutdown();
            instanceB.shutdown();
        }
    }

    // A refused credential must surface as an exception, so RateLimitFilter falls back to local
    // limits (threat #15) instead of a swallowed error reading as "allowed".
    @Test
    void refusedCredentialThrowsSoTheFilterCanFallBack() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.data.redis.host", redis.getHost())
                .withProperty("spring.data.redis.port", String.valueOf(redis.getMappedPort(6379)))
                .withProperty("spring.data.redis.username", TestcontainersConfig.REDIS_USER)
                .withProperty("spring.data.redis.password", "not-the-password");
        RateLimiterBackend backend = new RateLimiterBackend(environment);
        try {
            assertThatThrownBy(() -> backend.tryConsume("user:wrong-credential", 5))
                    .hasStackTraceContaining("WRONGPASS");
        } finally {
            backend.shutdown();
        }
    }

    // A hung Redis (paused container: connected, never answering) must time out, not block the
    // request thread, so the filter can fall back (threat #15).
    @Test
    void hungRedisTimesOutInsteadOfBlocking() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.data.redis.host", redis.getHost())
                .withProperty("spring.data.redis.port", String.valueOf(redis.getMappedPort(6379)))
                .withProperty("spring.data.redis.username", TestcontainersConfig.REDIS_USER)
                .withProperty("spring.data.redis.password", TestcontainersConfig.REDIS_PASSWORD);
        RateLimiterBackend backend = new RateLimiterBackend(environment);
        var docker = redis.getDockerClient();
        try {
            assertThat(backend.tryConsume("user:hung", 5).isConsumed()).isTrue();
            docker.pauseContainerCmd(redis.getContainerId()).exec();
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThatThrownBy(() -> backend.tryConsume("user:hung", 5)).isInstanceOf(Exception.class));
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
            backend.shutdown();
        }
    }

    // An unreachable host (non-routable address, so the connect gets no answer) fails within the
    // 1s connect timeout instead of Lettuce's 10s default.
    @Test
    void unreachableRedisFailsWithinTheConnectTimeout() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.data.redis.host", "10.255.255.1")
                .withProperty("spring.data.redis.port", "6379")
                .withProperty("spring.data.redis.username", TestcontainersConfig.REDIS_USER)
                .withProperty("spring.data.redis.password", TestcontainersConfig.REDIS_PASSWORD);
        RateLimiterBackend backend = new RateLimiterBackend(environment);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(4),
                    () -> assertThatThrownBy(() -> backend.tryConsume("user:unreachable", 5)).isInstanceOf(Exception.class));
        } finally {
            backend.shutdown();
        }
    }
}
