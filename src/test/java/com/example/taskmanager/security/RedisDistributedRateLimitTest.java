package com.example.taskmanager.security;

import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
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
        MockEnvironment environment = environment();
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

    // A request that arrives while another connects waits for that connect and uses its connection (the
    // shared bucket), instead of splitting the caller's count onto a fallback bucket.
    @Test
    void requestDuringAConnectWaitsForItAndSharesTheBucket() throws Exception {
        RateLimiterBackend backend = new RateLimiterBackend(environment());
        backend.connectWait = Duration.ofSeconds(30); // no race with a cold connect on a slow runner
        CountDownLatch held = new CountDownLatch(1);
        AtomicReference<Throwable> connectorError = new AtomicReference<>();
        Thread connector = new Thread(() -> {
            backend.connectLock.lock(); // a connect in progress...
            held.countDown();
            try {
                while (!backend.connectLock.hasQueuedThreads()) {
                    Thread.onSpinWait(); // until the request below is waiting for it
                }
                backend.probe(); // ...that completes (the lock is reentrant)
            } catch (Throwable e) {
                connectorError.set(e);
            } finally {
                backend.connectLock.unlock();
            }
        });
        try {
            connector.start();
            held.await();
            assertThat(backend.tryConsume("user:during-connect", 1).isConsumed()).isTrue();
            connector.join();
            assertThat(connectorError.get()).as("connector thread").isNull();
            assertThat(backend.tryConsume("user:during-connect", 1).isConsumed()).as("same Redis bucket").isFalse();
        } finally {
            backend.shutdown();
        }
    }

    // A connect that hangs longer than the wait still falls back quickly, rather than queueing requests.
    @Test
    void requestDuringAHungConnectGivesUpWithinTheTimeout() throws Exception {
        RateLimiterBackend backend = new RateLimiterBackend(environment());
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread connector = new Thread(() -> {
            backend.connectLock.lock();
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                backend.connectLock.unlock();
            }
        });
        try {
            connector.start();
            held.await();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertThatThrownBy(() -> backend.tryConsume("user:hung-connect", 1))
                    .isInstanceOf(RateLimiterBackend.ConnectingException.class));
        } finally {
            release.countDown();
            connector.join();
            backend.shutdown();
        }
    }

    private static MockEnvironment environment() {
        return new MockEnvironment()
                .withProperty("spring.data.redis.host", redis.getHost())
                .withProperty("spring.data.redis.port", String.valueOf(redis.getMappedPort(6379)))
                .withProperty("spring.data.redis.username", TestcontainersConfig.REDIS_USER)
                .withProperty("spring.data.redis.password", TestcontainersConfig.REDIS_PASSWORD);
    }

    // A refused credential must surface as an exception, so RateLimitFilter falls back to local
    // limits (threat #15) instead of a swallowed error reading as "allowed".
    @Test
    void refusedCredentialThrowsSoTheFilterCanFallBack() {
        MockEnvironment environment = environment().withProperty("spring.data.redis.password", "not-the-password");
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
        MockEnvironment environment = environment();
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
