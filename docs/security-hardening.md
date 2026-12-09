# 🛡️ Security Hardening

[← Back to the README](../README.md)

> The STRIDE threat model is in
> [`ThreatDragonModels/`](../ThreatDragonModels/Task_manager_threat_model/Task_manager_threat_model.json)
> (OWASP Threat Dragon), summarised in [SECURITY.md](../SECURITY.md). [case-studies.md](case-studies.md)
> writes up seven real problems found and fixed along the way.

## 🎫 JWT Audience

The resource server checks signature, expiry, issuer **and audience**: a token must list `task-manager-api`
in `aud` (`spring.security.oauth2.resourceserver.jwt.audiences`, env `JWT_AUDIENCE`). Otherwise a token the
realm issued to any other client, such as `admin-cli`, would be accepted. Keycloak adds the audience with an
`oidc-audience-mapper` on `springboot-app` and `taskmanager-spa`. Proof: `JwtAudienceValidationTest`.

## 🔒 Login Brute-force Protection

Keycloak locks an account temporarily after **5** failed logins (60s, growing to 15 min; failures reset after
12h; no permanent lockout), and a locked account gets the same `Invalid user credentials` error as a wrong
password, so lockouts don't reveal which usernames exist (threat #1). Admins unlock a user under
*Users → user → Brute force*. Proof: `KeycloakRealmExportTest` pins these settings.

> An existing Keycloak keeps its old realm: `--import-realm` skips realms that already exist. To pick up a
> realm change, recreate it: `docker compose up -d --force-recreate keycloak` on compose,
> `kubectl -n task-manager rollout restart deploy/keycloak` on kind (nothing restarts it automatically for a
> realm change, and the restart signs everyone out), or edit the realm in the admin console.

## 🔁 Redirect URIs and CORS

**Redirect URIs (threat #7).** Every client lists exact redirect and post-logout URIs (the SPA only its root,
`http://localhost:5173/`) and exact web origins. The public SPA client allows only the code flow with PKCE
S256; implicit flow, password grant and service account are off. `KeycloakRealmExportTest` fails on a
wildcard, query, fragment or dot segment, plain http to a non-loopback host, or a public client with a looser
flow; verified live against Keycloak.

**CORS (threat #39).** Only `/api/**` has a CORS policy: origins from `app.cors.allowed-origins` (env
`CORS_ALLOWED_ORIGINS`, default `http://localhost:5173`), no credentials (the SPA sends a Bearer header, never
cookies), methods `GET/POST/PUT/DELETE`, headers `Authorization` and `Content-Type`. Each origin must be an
exact lower-case `https://host[:port]` without an explicit default port (`:443`, or `:80` for `http`);
plain `http` is allowed only for loopback. Anything else, such as `*`, a pattern, a path or `null`, fails
startup. Proof: `CorsConfigTest`,
`CorsOriginValidationTest`.

## 🚦 Rate Limiting

`RateLimitFilter` throttles with [Bucket4j](https://bucket4j.com/) token buckets stored in **Redis**, so the
limit is shared across replicas. Authenticated callers are keyed by user, anonymous ones by client IP (IPv6
per /64). `X-Forwarded-For` is trusted from **no** proxy by default; behind an ingress, set `TRUSTED_PROXIES`
(Helm `config.trustedProxies`) so a client can't rotate the header for fresh buckets (threat #16). Actuator
is not rate limited.

A throttled request gets `429` with `Retry-After` and a ProblemDetail body; responses carry
`X-Rate-Limit-Remaining`. The `rate_limit_exceeded_total` counter is tagged by key type and a fixed endpoint
group, never the raw path, so it can't grow a series per URL (threat #53).

**When Redis is unavailable** (down, slow or refusing the credential), the filter falls back to per-instance
buckets with the same limits instead of failing open (threat #15). Callers still get `429` and the stricter
endpoints keep their limits; in fallback the limit is per instance. Commands time out after 1s, Redis is
retried after 10s, and the fallback map is capped while keeping throttled callers throttled. Registration
has its own Redis bucket. The `rate_limit_backend_degraded` gauge drives the `RateLimiterDegraded` alert,
`rate_limit_fallback_total{reason}` the `RateLimiterConnectFallbacks` alert (both unit-tested with
`promtool`), and each Redis failure counts in `rate_limit_backend_error_total`.
Proof: `RateLimitFilterTest`, `RateLimitFallbackTest`, `RedisDistributedRateLimitTest`, `ForwardedHeaderTrustTest`.

```properties
rate-limit.enabled=true
rate-limit.public-requests-per-minute=20          # anonymous, per IP
rate-limit.authenticated-requests-per-minute=60   # per user
rate-limit.registration-requests-per-minute=5     # /api/v1/users/register
rate-limit.assistant-requests-per-minute=10       # /api/v1/assistant/query
```

## ⚡ Caching

`findTask` is cached in Redis (cache-aside), keyed by `tenant:owner:id`: cached reads skip Postgres and its
RLS, so the tenant in the key scopes them (threat #27). Updates and deletes evict the entry **after commit**,
under the task's real owner. Values are JSON bound to `TaskDto`, never Java serialization, so a value planted
in Redis can't become an arbitrary object (threat #28). The cache fails open: a Redis error falls through to
the database. TTL: `cache.tasks.ttl-minutes`. Proof: `CacheIntegrationTest`.

## 🔍 Full-text Search

`GET /api/v1/tasks/search?q=…&completed=…` searches task titles and descriptions in **Elasticsearch**, with
highlighting and paging, scoped to the caller's owner and tenant. Elasticsearch has no row-level security,
so `TaskSearchService` is the only code that queries it, takes the tenant from the request (never from its
callers) and puts it in every query; no tenant means no results (threat #29). `TenantScopeGuardTest` fails
if other code touches an Elasticsearch API. The index is kept in sync from the Kafka event stream, and
search is best-effort: if Elasticsearch is down it returns empty results.

**Query cost (threat #31).** `q` only goes into a `multi_match` (bool_prefix) query, so `*`, `/regex/`, `~`,
`AND/NOT` and `field:` are plain words. It's capped at 200 characters (longer is a 400), and each search has
a 2s timeout. Proof: `TaskSearchQueryShapeTest`, `TaskSearchTest`.

## 🔑 Kafka Authentication

The broker requires **SASL/SCRAM-SHA-512** (over `SASL_PLAINTEXT`: authenticated, not encrypted; threat #40)
in compose and on kind, with a default-deny authorizer (threat #32). Credentials for the app, `kafka-ui` and
the broker itself are seeded when the storage is formatted, so the broker never serves an unauthenticated
client listener. `ANONYMOUS` is a super user only for the in-pod `CONTROLLER` listener, which is never exposed.
The app's JAAS line is never in the jar (dev: `config/`; Kubernetes: the app Secret, Helm
`secrets.kafkaSaslJaasConfig` required).

> Dev credentials are plaintext in `docker-compose.yml` and `config/application.properties`, like the other
> local-dev values. kind uses a random app password from tfvars; the inter-broker credential is still a
> fixed dev value.

## 🔑 Redis and Elasticsearch Authentication

Neither store is open on the network (threats #28 and #30), in compose, on kind and in the tests alike:

- **Redis** starts through `redis/start-with-acl.sh`: the default user is off, and the app's user
  `taskmanager-app` may run everything except the `@dangerous` commands (`FLUSHALL`, `CONFIG`, `KEYS`, …;
  `INFO` stays for the health check). Unauthenticated clients get `NOAUTH`.
- **Elasticsearch** runs with security on: anonymous requests get `401`, and the `elastic` superuser has no
  password. The app logs in as a file-realm user whose role covers only the `tasks` index (plus cluster
  health).

Neither password is in the jar (dev: `config/`; Kubernetes: the app Secret). Traffic inside the cluster is
not encrypted (threat #40). Proof: `BackingServiceAuthTest`.

## 🔒 Security Headers

Every response sets:

- `Strict-Transport-Security` (1 year, includeSubDomains, preload), over HTTPS
- `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`
- `Content-Security-Policy`: scripts and styles `'self'` only, `object-src 'none'`, `base-uri 'self'`. Only
  Swagger UI's pages allow inline styles, `data:` icons and a connection to Keycloak's token endpoint. Proof:
  `ContentSecurityPolicyTest` (also fails if a template gains inline code).
- `Referrer-Policy: strict-origin-when-cross-origin`
- `Permissions-Policy: camera=(), microphone=(), geolocation=()`

## 🍪 CSRF and Filter Chains

Three `SecurityFilterChain`s, so browser cookies can never authenticate the API (threat #55):

- **Actuator** (management port and `/actuator/**`): stateless, no login, not rate limited; only
  `health`, `info` and `prometheus`, anything else `403`.
- **`/api/**`**: stateless and Bearer-only. It never reads a session, so a browser's `JSESSIONID` gets `401`;
  CSRF is off on this chain only, since it has no cookies to protect.
- **Everything else** (`oauth2Login`, `/dashboard`, `/logout`, Swagger UI): session-based, CSRF **on**.

Proof: `LoginControllerCsrfTest`.

## ✅ Input Validation

Requests bind dedicated DTOs, never entities, so callers can't set `id`, `version`, tenant or `roles`
(threat #14). Bean Validation rules:

- **username**: 3–50 characters, letters, digits and `. _ -`
- **password**: 8–72 characters and at most 72 bytes in UTF-8 (bcrypt's limit), with upper- and lower-case
  letters, a digit and a special character
- **task**: title 1–255 characters, description up to 4000 (also a database `CHECK`), so one task can't
  inflate the outbox, Kafka, the index, embeddings or the prompt (threat #54)

Failures return `400` with a per-field `errors` map. Usernames are global: a name taken in any tenant returns
the same `409`, checked by a `SECURITY DEFINER` function that sees every tenant (threat #13).
