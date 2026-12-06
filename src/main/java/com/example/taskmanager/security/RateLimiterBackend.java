package com.example.taskmanager.security;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Redis-backed Bucket4j buckets, so the rate limit is shared across all app replicas (the previous
 * in-memory map enforced the limit per instance — N replicas meant N× the intended limit).
 *
 * The Redis connection is established lazily and rebuilt on demand, so the app boots even when Redis
 * is down. The connect and every command have a 1s timeout, commands are rejected while disconnected,
 * and a request that finds another one connecting waits up to 1s for it and then uses its connection, so
 * requests at startup share the Redis buckets too. A connect can take longer (connect plus handshake);
 * such waiters give up and fall back. The wait only happens while the first connection is being made
 * (it's never rebuilt), so a hung Redis costs a request thread at most a second once, then a failed
 * connect switches everyone to the fallback without waiting; callers treat a thrown
 * exception as "backend unavailable" and fall back to {@link LocalRateLimiter} (threat #15). Bucket
 * keys carry a TTL (refill window) so stale entries expire on their own — no cleanup job needed.
 *
 * <p>The Redis address is read at first use, not at construction: this bean is created very early (via the
 * filter's servlet registration) on an embedded server, before late-registered properties such as a test
 * container's address exist.
 */
@Component
public class RateLimiterBackend {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterBackend.class);

    private final Environment environment;
    private volatile RedisClient redisClient;
    private volatile LettuceBasedProxyManager<String> proxyManager;
    private volatile StatefulRedisConnection<String, byte[]> connection;
    // Package-private for tests that hold it to simulate a connect in progress.
    final ReentrantLock connectLock = new ReentrantLock();
    // How long a request waits for another's connect; package-private so a test can widen it.
    volatile Duration connectWait = COMMAND_TIMEOUT;

    public RateLimiterBackend(Environment environment) {
        this.environment = environment;
    }

    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(1);

    /** The bucket shape for every rate limit, shared with {@link LocalRateLimiter} so both enforce the same. */
    static Bandwidth perMinute(int tokensPerMinute) {
        return Bandwidth.builder().capacity(tokensPerMinute).refillGreedy(tokensPerMinute, Duration.ofMinutes(1)).build();
    }

    /** Consumes one token for {@code key}; throws if Redis is unreachable or refuses the credential. */
    public ConsumptionProbe tryConsume(String key, int tokensPerMinute) {
        BucketConfiguration configuration = BucketConfiguration.builder().addLimit(perMinute(tokensPerMinute)).build();
        return proxyManager().builder().build(key, configuration).tryConsumeAndReturnRemaining(1);
    }

    /** PING over the rate limiter's own connection, for the periodic health check; throws like tryConsume. */
    public void probe() {
        proxyManager();
        connection.sync().ping();
    }

    private LettuceBasedProxyManager<String> proxyManager() {
        LettuceBasedProxyManager<String> local = this.proxyManager;
        if (local != null) {
            return local;
        }
        if (!connectLock.tryLock()) {
            return awaitConnectInProgress();
        }
        try {
            if (this.proxyManager == null) {
                if (this.redisClient == null) {
                    RedisClient client = RedisClient.create(redisUri());
                    // Bucket4j waits on Lettuce futures with no timeout of its own. Lettuce's defaults already
                    // time out commands after the URI's timeout; pinned here so that never rests on a
                    // default, and commands are rejected (not queued) while disconnected.
                    // The connect itself has its own timeout (default 10s), so bound it too.
                    client.setOptions(ClientOptions.builder()
                            .socketOptions(SocketOptions.builder().connectTimeout(COMMAND_TIMEOUT).build())
                            .timeoutOptions(TimeoutOptions.enabled(COMMAND_TIMEOUT))
                            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                            .build());
                    this.redisClient = client;
                }
                StatefulRedisConnection<String, byte[]> connected =
                        redisClient.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
                this.connection = connected;
                this.proxyManager = LettuceBasedProxyManager.builderFor(connected)
                        .withExpirationStrategy(ExpirationAfterWriteStrategy
                                .basedOnTimeForRefillingBucketUpToMax(Duration.ofMinutes(1)))
                        .build();
            }
            return this.proxyManager;
        } finally {
            connectLock.unlock();
        }
    }

    /**
     * Another thread is connecting: wait for it (up to {@link #connectWait}) and use its connection,
     * so a request at startup doesn't split a caller's count onto a fallback bucket. A connect that takes
     * longer, or fails, throws {@link ConnectingException}; this thread never starts a second connect.
     */
    private LettuceBasedProxyManager<String> awaitConnectInProgress() {
        try {
            if (!connectLock.tryLock(connectWait.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new ConnectingException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectingException();
        }
        try {
            LettuceBasedProxyManager<String> connected = this.proxyManager;
            if (connected == null) {
                throw new ConnectingException(); // the other connect failed; its caller recorded that
            }
            return connected;
        } finally {
            connectLock.unlock();
        }
    }

    private RedisURI redisUri() {
        RedisURI.Builder uri = RedisURI.builder()
                .withHost(environment.getProperty("spring.data.redis.host", "localhost"))
                .withPort(environment.getProperty("spring.data.redis.port", Integer.class, 6379))
                .withTimeout(COMMAND_TIMEOUT); // connect and sync timeout
        String username = environment.getProperty("spring.data.redis.username", "");
        String password = environment.getProperty("spring.data.redis.password", "");
        if (password.isBlank()) {
            // Every deployed Redis requires auth (threat #28), so this means a missing secret: every
            // call will fail with NOAUTH and the filter runs on per-instance fallback limits.
            log.warn("spring.data.redis.password is not set; rate limiting will use per-instance fallback limits against an authenticated Redis");
        } else {
            if (username.isBlank()) {
                uri.withPassword(password.toCharArray());
            } else {
                uri.withAuthentication(username, password.toCharArray());
            }
        }
        return uri.build();
    }

    /** Another request is still connecting after the wait; not a Redis failure, so callers fall back without degrading. */
    static final class ConnectingException extends IllegalStateException {
        ConnectingException() {
            super("Redis connection for rate limiting is being established");
        }
    }

    @PreDestroy
    void shutdown() {
        RedisClient client = this.redisClient;
        if (client != null) {
            client.shutdown();
        }
    }
}
