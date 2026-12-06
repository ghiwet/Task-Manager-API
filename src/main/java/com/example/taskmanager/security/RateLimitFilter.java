package com.example.taskmanager.security;

import com.example.taskmanager.config.RateLimitProperties;
import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bucket4j rate limiting, with buckets in Redis so limits are shared across replicas. Authenticated
 * callers are keyed per user (with a stricter bucket for the AI assistant and registration); anonymous
 * callers per client IP. Placed in the api and browser chains only.
 *
 * <p>If Redis can't be used (down, timing out, or refusing the app's credential) the filter falls back
 * to {@link LocalRateLimiter}'s per-instance buckets rather than failing open, so the API, the costly
 * assistant and registration included, is never unlimited (threat #15). The {@code
 * rate.limit.backend.degraded} gauge is 1 while in fallback, for the RateLimiterDegraded alert, and
 * entering and leaving fallback is logged once each rather than per request.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final RateLimitProperties properties;
    private final RateLimiterBackend backend;
    private final LocalRateLimiter fallback;
    private final MeterRegistry meterRegistry;
    // 0 while Redis is healthy; otherwise the time (millis) after which one request may retry it.
    private final AtomicLong degradedUntil = new AtomicLong();
    // rate.limit.fallback.total by reason, built once: fallback is the hot path during an outage.
    private final Counter fallbackConnecting;
    private final Counter fallbackDegraded;
    private final Counter fallbackFailure;
    private final Clock clock;

    static final Duration RETRY_BACKEND_AFTER = Duration.ofSeconds(10);

    @Autowired
    public RateLimitFilter(RateLimitProperties properties, RateLimiterBackend backend, LocalRateLimiter fallback,
                           MeterRegistry meterRegistry) {
        this(properties, backend, fallback, meterRegistry, Clock.systemUTC());
    }

    RateLimitFilter(RateLimitProperties properties, RateLimiterBackend backend, LocalRateLimiter fallback,
                    MeterRegistry meterRegistry, Clock clock) {
        this.clock = clock;
        this.properties = properties;
        this.backend = backend;
        this.fallback = fallback;
        this.meterRegistry = meterRegistry;
        this.fallbackConnecting = fallbackCounter(meterRegistry, "connecting");
        this.fallbackDegraded = fallbackCounter(meterRegistry, "degraded");
        this.fallbackFailure = fallbackCounter(meterRegistry, "failure");
        Gauge.builder("rate.limit.backend.degraded", degradedUntil, d -> d.get() == 0 ? 0 : 1)
                .description("1 while rate limiting runs on per-instance fallback buckets")
                .register(meterRegistry);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!properties.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean authenticated = auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal());
        String path = RequestPaths.withinApplication(request);

        String key;
        String keyType;
        int limit;

        if (authenticated && isAssistantEndpoint(path)) {
            key = "assistant:" + auth.getName(); // own bucket for the costly AI endpoint
            keyType = "assistant";
            limit = properties.getAssistantRequestsPerMinute();
        } else if (authenticated && isRegistrationEndpoint(request, path)) {
            // Own key: Bucket4j fixes a Redis bucket's limit when the key is created, so sharing
            // "user:" with the 60/min bucket would let either limit stand in for the other.
            key = "register:" + auth.getName();
            keyType = "register";
            limit = properties.getRegistrationRequestsPerMinute();
        } else if (authenticated) {
            key = "user:" + auth.getName();
            keyType = "user";
            limit = properties.getAuthenticatedRequestsPerMinute();
        } else {
            key = "ip:" + resolveClientIp(request);
            keyType = "ip";
            limit = properties.getPublicRequestsPerMinute();
        }

        ConsumptionProbe probe = consume(key, limit);

        if (probe.isConsumed()) {
            response.setHeader("X-Rate-Limit-Remaining", String.valueOf(probe.getRemainingTokens()));
            filterChain.doFilter(request, response);
        } else {
            long retryAfterSeconds = Math.max(1, probe.getNanosToWaitForRefill() / 1_000_000_000);
            meterRegistry.counter("rate.limit.exceeded.total",
                    "key_type", keyType, "endpoint", endpointGroup(request, path)).increment();

            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
            response.setHeader("X-Rate-Limit-Remaining", "0");
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write(
                    "{\"type\":\"about:blank\",\"title\":\"Too Many Requests\",\"status\":429,\"detail\":\"Rate limit exceeded. Try again in "
                            + retryAfterSeconds + " seconds.\"}"
            );
        }
    }

    /**
     * Shared Redis bucket, or the local fallback while Redis is failing. After a failure Redis is
     * skipped for {@link #RETRY_BACKEND_AFTER}; then a single request claims the retry (CAS on the
     * deadline) while the rest stay on the fallback, so an outage never puts a timeout on every
     * request. Only that retry can clear the degraded state, so a slow success that started before
     * another request's failure can't flip it back.
     */
    private ConsumptionProbe consume(String key, int limit) {
        // 0 on the healthy path: a success there must not clear a failure another request just recorded.
        long claimed = 0;
        long until = degradedUntil.get();
        if (until != 0) {
            long now = clock.millis();
            long retryClaim = now + RETRY_BACKEND_AFTER.toMillis();
            if (now < until || !degradedUntil.compareAndSet(until, retryClaim)) {
                return fallback(key, limit, fallbackDegraded);
            }
            claimed = retryClaim;
        }
        try {
            ConsumptionProbe probe = backend.tryConsume(key, limit);
            markHealthy(claimed);
            return probe;
        } catch (RateLimiterBackend.ConnectingException ex) {
            return fallback(key, limit, fallbackConnecting); // another request is still connecting; not a failure
        } catch (Exception ex) {
            markFailed(ex);
            return fallback(key, limit, fallbackFailure);
        }
    }

    // Every request served from a per-instance bucket, by reason: such requests don't share the Redis count.
    private ConsumptionProbe fallback(String key, int limit, Counter reason) {
        reason.increment();
        return fallback.tryConsume(key, limit);
    }

    /**
     * Checks Redis every 30s regardless of traffic, so the degraded gauge (and its alert) neither stays
     * on after a recovery during a quiet period nor misses a credential lost while idle.
     */
    @Scheduled(fixedDelayString = "${rate-limit.health-check-interval-ms:30000}")
    void checkBackend() {
        if (!properties.isEnabled()) {
            return;
        }
        long claimed = degradedUntil.get();
        try {
            backend.probe();
            markHealthy(claimed);
        } catch (RateLimiterBackend.ConnectingException ex) {
            // A request is connecting right now; check again next time.
        } catch (Exception ex) {
            markFailed(ex);
        }
    }

    private static Counter fallbackCounter(MeterRegistry registry, String reason) {
        return Counter.builder("rate.limit.fallback.total").tag("reason", reason)
                .description("Requests served from per-instance fallback buckets").register(registry);
    }

    private void markHealthy(long claimed) {
        if (claimed != 0 && degradedUntil.compareAndSet(claimed, 0)) {
            fallback.clear(); // back on Redis: don't keep the outage's buckets in memory
            log.info("Rate limit backend recovered; using shared Redis buckets again");
        }
    }

    private void markFailed(Exception ex) {
        meterRegistry.counter("rate.limit.backend.error.total").increment();
        if (degradedUntil.getAndSet(clock.millis() + RETRY_BACKEND_AFTER.toMillis()) == 0) {
            // Class name only: exception messages are free text from Redis/Bucket4j (threat #35).
            log.warn("Rate limit backend unavailable ({}); falling back to per-instance limits", ex.getClass().getName());
        }
    }

    /**
     * Bounded tag value for the exceeded counter. Never the raw URI: it's client-controlled, so a throttled
     * caller could mint a meter per random path (threat #53). The route template isn't known yet either,
     * since this filter runs before Spring MVC matches a handler.
     */
    private static String endpointGroup(HttpServletRequest request, String path) {
        if (isAssistantEndpoint(path)) {
            return "assistant";
        }
        if (isRegistrationEndpoint(request, path)) {
            return "register";
        }
        return path.startsWith("/api/") ? "api" : "other";
    }

    private static boolean isRegistrationEndpoint(HttpServletRequest request, String path) {
        return "POST".equalsIgnoreCase(request.getMethod()) && "/api/v1/users/register".equals(path);
    }

    private static boolean isAssistantEndpoint(String path) {
        return path.startsWith("/api/v1/assistant/");
    }

    /**
     * The client IP as resolved by Tomcat's RemoteIpValve ({@code server.forward-headers-strategy=native}),
     * which honours X-Forwarded-For only from configured trusted proxies. Never read the header here: it's
     * client-controlled, and rotating it would buy a fresh bucket per request (threat #16). IPv6 callers
     * are keyed by their /64, the usual per-host allocation, so rotating addresses within it doesn't buy
     * fresh buckets either.
     */
    static String resolveClientIp(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        if (address == null || !address.contains(":")) {
            return address;
        }
        try {
            byte[] bytes = InetAddress.getByName(address).getAddress();
            if (bytes.length != 16) {
                return address;
            }
            byte[] prefix = new byte[16];
            System.arraycopy(bytes, 0, prefix, 0, 8);
            return InetAddress.getByAddress(prefix).getHostAddress() + "/64";
        } catch (UnknownHostException ex) {
            return address;
        }
    }
}
