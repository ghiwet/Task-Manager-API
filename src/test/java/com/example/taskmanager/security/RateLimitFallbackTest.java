package com.example.taskmanager.security;

import com.example.taskmanager.config.RateLimitProperties;
import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Threat #15: when Redis can't be used the filter falls back to per-instance buckets instead of
 * letting everything through, keeps the stricter assistant and registration limits, reports the
 * degraded state on a gauge (kept accurate by a periodic check and immune to racing requests), and
 * retries a failing Redis with one request at a time rather than every request.
 */
@ExtendWith(OutputCaptureExtension.class)
class RateLimitFallbackTest {

    private final RateLimiterBackend backend = mock(RateLimiterBackend.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MutableClock clock = new MutableClock();
    private final LocalRateLimiter local = new LocalRateLimiter();
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setAuthenticatedRequestsPerMinute(5);
        properties.setAssistantRequestsPerMinute(2);
        properties.setRegistrationRequestsPerMinute(1);
        properties.setPublicRequestsPerMinute(3);
        filter = new RateLimitFilter(properties, backend, local, meters, clock);
        when(backend.tryConsume(anyString(), anyInt())).thenThrow(new IllegalStateException("NOAUTH"));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void redisFailureFallsBackToLocalLimitsInsteadOfFailingOpen() throws Exception {
        signIn("alice");
        for (int i = 0; i < 5; i++) {
            assertThat(call("GET", "/api/v1/tasks")).isEqualTo(200);
        }
        assertThat(call("GET", "/api/v1/tasks")).as("6th request over the 5/min limit").isEqualTo(429);
        assertThat(degraded()).isEqualTo(1.0);
    }

    // Threat #35: a Redis error can quote the key (user:<name>); the warning names the exception class only.
    @Test
    void fallbackWarningDoesNotEchoTheBackendError(CapturedOutput output) throws Exception {
        reset(backend);
        when(backend.tryConsume(anyString(), anyInt()))
                .thenThrow(new IllegalStateException("ERR key user:dave-LEAKCHECK not reachable"));
        signIn("dave");
        assertThat(call("GET", "/api/v1/tasks")).isEqualTo(200);
        assertThat(output.getAll()).contains("falling back to per-instance limits")
                .contains(IllegalStateException.class.getName()).doesNotContain("LEAKCHECK");
    }

    @Test
    void costlyEndpointsKeepTheirStricterLimitsInFallback() throws Exception {
        signIn("bob");
        assertThat(call("POST", "/api/v1/assistant/query")).isEqualTo(200);
        assertThat(call("POST", "/api/v1/assistant/query")).isEqualTo(200);
        assertThat(call("POST", "/api/v1/assistant/query")).as("assistant: 2/min").isEqualTo(429);

        assertThat(call("POST", "/api/v1/users/register")).isEqualTo(200);
        assertThat(call("POST", "/api/v1/users/register")).as("registration: 1/min").isEqualTo(429);
    }

    @Test
    void anonymousCallersAreLimitedPerIpInFallback() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(call("GET", "/login")).isEqualTo(200);
        }
        assertThat(call("GET", "/login")).isEqualTo(429);
    }

    @Test
    void failingRedisIsSkippedDuringTheBackOffThenRetriedAndRecovers() throws Exception {
        signIn("carol");
        call("GET", "/api/v1/tasks");
        call("GET", "/api/v1/tasks");
        call("GET", "/api/v1/tasks");
        verify(backend, times(1)).tryConsume(anyString(), anyInt());

        reset(backend);
        ConsumptionProbe ok = ConsumptionProbe.consumed(10, 0);
        when(backend.tryConsume(anyString(), anyInt())).thenReturn(ok);
        clock.advance(RateLimitFilter.RETRY_BACKEND_AFTER.toMillis() + 1);

        assertThat(call("GET", "/api/v1/tasks")).isEqualTo(200);
        verify(backend, times(1)).tryConsume("user:carol", 5);
        assertThat(degraded()).as("recovered").isEqualTo(0.0);
        assertThat(local.size()).as("fallback buckets dropped on recovery").isZero();
    }

    // Bucket4j fixes a Redis bucket's limit when its key is created, so registration needs its own key.
    @Test
    void registrationHasItsOwnRedisBucket() throws Exception {
        reset(backend);
        when(backend.tryConsume(anyString(), anyInt())).thenReturn(ConsumptionProbe.consumed(10, 0));
        signIn("frank");
        call("GET", "/api/v1/tasks");
        call("POST", "/api/v1/users/register");
        verify(backend).tryConsume("user:frank", 5);
        verify(backend).tryConsume("register:frank", 1);
    }

    // Another request connecting to Redis isn't a Redis failure: fall back once, don't degrade.
    @Test
    void connectInProgressFallsBackWithoutDegrading() throws Exception {
        reset(backend);
        when(backend.tryConsume(anyString(), anyInt())).thenThrow(new RateLimiterBackend.ConnectingException());
        signIn("gina");
        assertThat(call("GET", "/api/v1/tasks")).isEqualTo(200);
        assertThat(degraded()).isEqualTo(0.0);
        assertThat(meters.counter("rate.limit.fallback.total", "reason", "connecting").count()).isEqualTo(1.0);
    }

    // Every request served from a per-instance bucket is counted by reason, so a split count is visible.
    @Test
    void fallbackRequestsAreCountedByReason() throws Exception {
        reset(backend);
        when(backend.tryConsume(anyString(), anyInt())).thenThrow(new IllegalStateException("redis down"));
        signIn("hank");
        call("GET", "/api/v1/tasks"); // fails over: "failure"
        call("GET", "/api/v1/tasks"); // within the back-off: "degraded"
        assertThat(meters.counter("rate.limit.fallback.total", "reason", "failure").count()).isEqualTo(1.0);
        assertThat(meters.counter("rate.limit.fallback.total", "reason", "degraded").count()).isEqualTo(1.0);
    }

    // Flooding the map with new keys trims the fullest buckets, never an exhausted (throttled) one.
    @Test
    void trimmingKeepsThrottledBuckets() {
        LocalRateLimiter limiter = new LocalRateLimiter();
        limiter.tryConsume("ip:victim", 1);
        assertThat(limiter.tryConsume("ip:victim", 1).isConsumed()).isFalse();
        for (int i = 0; i < LocalRateLimiter.MAX_BUCKETS * 2; i++) {
            limiter.tryConsume("ip:flood-" + i, 20);
        }
        assertThat(limiter.tryConsume("ip:victim", 1).isConsumed()).as("still throttled").isFalse();
    }

    @Test
    void fallbackBucketsAreBounded() {
        LocalRateLimiter limiter = new LocalRateLimiter();
        for (int i = 0; i < LocalRateLimiter.MAX_BUCKETS + 500; i++) {
            limiter.tryConsume("ip:10.0." + i, 20);
        }
        assertThat(limiter.size()).isLessThanOrEqualTo(LocalRateLimiter.MAX_BUCKETS);
    }

    // Concurrent floods of new keys: the map never passes the hard limit (cap + a tenth), and a throttled
    // caller stays throttled.
    @Test
    void concurrentFloodStaysBoundedAndKeepsThrottledBuckets() throws Exception {
        LocalRateLimiter limiter = new LocalRateLimiter();
        limiter.tryConsume("ip:victim", 1);
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                runs.add(pool.submit(() -> {
                    for (int i = 0; i < LocalRateLimiter.MAX_BUCKETS; i++) {
                        limiter.tryConsume("ip:flood-" + id + "-" + i, 20);
                    }
                }));
            }
            for (Future<?> run : runs) {
                run.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(limiter.size()).isLessThanOrEqualTo(LocalRateLimiter.HARD_LIMIT + threads);
        assertThat(limiter.tryConsume("ip:victim", 1).isConsumed()).as("still throttled").isFalse();
    }

    // A trim that can't keep up (simulated by holding its lock) lets the map pass the cap only up to the
    // hard limit; there new keys wait for the trim instead of growing the map further.
    @Test
    void newKeysWaitAtTheHardLimitWhileATrimRuns() throws Exception {
        ReentrantLock trimLock = new ReentrantLock();
        LocalRateLimiter limiter = new LocalRateLimiter(trimLock);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread trimmer = new Thread(() -> {
            trimLock.lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                trimLock.unlock();
            }
        });
        trimmer.start();
        locked.await();
        Thread flood = new Thread(() -> {
            for (int i = 0; i < LocalRateLimiter.HARD_LIMIT * 2; i++) {
                limiter.tryConsume("ip:flood-" + i, 20);
            }
        });
        flood.start();
        flood.join(5_000);
        try {
            assertThat(flood.isAlive()).as("waits at the hard limit").isTrue();
            assertThat(limiter.size()).isEqualTo(LocalRateLimiter.HARD_LIMIT);
        } finally {
            release.countDown();
            flood.join(30_000);
            trimmer.join();
        }
        assertThat(limiter.size()).isLessThanOrEqualTo(LocalRateLimiter.HARD_LIMIT);
    }

    // A trim goes down to a tenth under the cap even after an overshoot, so the next one isn't one key away.
    @Test
    void trimLeavesHeadroomAfterAnOvershoot() throws Exception {
        ReentrantLock trimLock = new ReentrantLock();
        LocalRateLimiter limiter = new LocalRateLimiter(trimLock);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread trimmer = new Thread(() -> {
            trimLock.lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                trimLock.unlock();
            }
        });
        trimmer.start();
        locked.await();
        // While "a trim runs", the map overshoots to just under the hard limit without anyone waiting.
        for (int i = 0; i < LocalRateLimiter.HARD_LIMIT - 1; i++) {
            limiter.tryConsume("ip:a-" + i, 20);
        }
        assertThat(limiter.size()).isEqualTo(LocalRateLimiter.HARD_LIMIT - 1);
        release.countDown();
        trimmer.join();

        limiter.tryConsume("ip:next", 20); // the next new key trims
        assertThat(limiter.size()).isLessThanOrEqualTo(LocalRateLimiter.MAX_BUCKETS - LocalRateLimiter.MAX_BUCKETS / 10 + 1);
    }

    // A success that started before another request's failure must not clear the degraded state.
    @Test
    void slowHealthySuccessDoesNotClearAConcurrentFailure() throws Exception {
        reset(backend);
        CountDownLatch slowCallStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(backend.tryConsume(eq("user:slow"), anyInt())).thenAnswer(inv -> {
            slowCallStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            return ConsumptionProbe.consumed(10, 0);
        });
        when(backend.tryConsume(eq("user:failing"), anyInt())).thenThrow(new IllegalStateException("down"));

        Thread slow = new Thread(() -> callAs("slow"));
        slow.start();
        assertThat(slowCallStarted.await(5, TimeUnit.SECONDS)).isTrue();
        callAs("failing");
        release.countDown();
        slow.join(5_000);

        assertThat(degraded()).as("still degraded").isEqualTo(1.0);
    }

    // When the back-off ends, one request retries Redis; the others keep using the fallback meanwhile.
    @Test
    void onlyOneRequestRetriesRedisWhenTheBackOffEnds() throws Exception {
        signIn("dave");
        call("GET", "/api/v1/tasks"); // fails, degraded
        reset(backend);
        CountDownLatch retryStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(backend.tryConsume(anyString(), anyInt())).thenAnswer(inv -> {
            retryStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            return ConsumptionProbe.consumed(10, 0);
        });
        clock.advance(RateLimitFilter.RETRY_BACKEND_AFTER.toMillis() + 1);

        Thread retry = new Thread(() -> callAs("erin"));
        retry.start();
        assertThat(retryStarted.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 3; i++) {
            assertThat(call("GET", "/api/v1/tasks")).isEqualTo(200);
        }
        verify(backend, times(1)).tryConsume(anyString(), anyInt());
        release.countDown();
        retry.join(5_000);
        assertThat(degraded()).as("the retry succeeded").isEqualTo(0.0);
    }

    // The periodic check keeps the gauge true without traffic: it notices failure and recovery.
    @Test
    void scheduledCheckTracksTheBackendWithoutTraffic() {
        reset(backend);
        doThrow(new IllegalStateException("WRONGPASS")).when(backend).probe();
        filter.checkBackend();
        assertThat(degraded()).isEqualTo(1.0);

        reset(backend);
        filter.checkBackend();
        assertThat(degraded()).isEqualTo(0.0);
    }

    @Test
    void anonymousIpv6CallersShareABucketPerSlash64() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(callFrom("2001:db8:1:2::" + (i + 1))).isEqualTo(200);
        }
        assertThat(callFrom("2001:db8:1:2:ffff::9")).as("same /64, 4th request").isEqualTo(429);
        assertThat(callFrom("2001:db8:1:3::1")).as("another /64").isEqualTo(200);
        assertThat(RateLimitFilter.resolveClientIp(request("203.0.113.7"))).isEqualTo("203.0.113.7");
    }

    private void callAs(String user) {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(user, null, "ROLE_USER"));
        try {
            call("GET", "/api/v1/tasks");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private int callFrom(String remoteAddr) throws Exception {
        MockHttpServletRequest request = request(remoteAddr);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        return response.getStatus();
    }

    private static MockHttpServletRequest request(String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login");
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    private int call(String method, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr("203.0.113.7");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> ((MockHttpServletResponse) res).setStatus(200);
        filter.doFilter(request, response, chain);
        return response.getStatus();
    }

    private static void signIn(String user) {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(user, null, "ROLE_USER"));
    }

    private double degraded() {
        return meters.get("rate.limit.backend.degraded").gauge().value();
    }

    private static final class MutableClock extends Clock {
        private long millis = 1_000_000;

        void advance(long by) {
            millis += by;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
