# 🛡️ Security Hardening

[← Back to the README](../README.md)

> A STRIDE threat model for this system (runtime data flows + the delivery pipeline) is maintained in
> [`ThreatDragonModels/`](../ThreatDragonModels/Task_manager_threat_model/Task_manager_threat_model.json)
> (OWASP Threat Dragon format). [`docs/case-studies.md`](case-studies.md) writes up seven real problems
> found and fixed along the way (Kafka auth, prompt injection, secrets handling, key rotation, network
> exposure): the wrong first assumption, the root cause, the fix and how it was verified.

## 🎫 JWT Audience

The resource server checks signature, expiry, issuer **and audience**: a token must list `task-manager-api`
in `aud` (`spring.security.oauth2.resourceserver.jwt.audiences`, env `JWT_AUDIENCE`). Without that check,
a token the realm issued to *any* client — another app, or a built-in client like `admin-cli` — would be
accepted. Keycloak adds the audience through an `oidc-audience-mapper` on the `springboot-app` and
`taskmanager-spa` clients (`keycloak/realm-export.json`); a client without the mapper gets `401`.

## 🔒 Login Brute-force Protection

Keycloak's brute-force detection is on for `myrealm` (threat #1): after **5** failed logins an account is
locked temporarily — 60s, growing per lockout up to 15 min, failures reset after 12h — and logins faster
than 1s apart add a 60s wait. A locked account gets the same `Invalid user credentials` error as a wrong
password, so lockouts don't reveal which usernames exist. Admins can unlock a user under
*Users → user → Brute force*. Local registration (`/api/v1/users/register`) has its own strict rate limit.

> **Upgrading an existing Keycloak:** `--import-realm` skips a realm that already exists, so a running
> Keycloak keeps issuing tokens without the audience and every API call gets `401`. Recreate it to
> re-import the realm: `docker compose up -d --force-recreate keycloak` (the compose Keycloak has no data
> volume). In a cluster, recreate the Keycloak pod or add the mapper in the admin console.

## 🔁 Exact Redirect URIs and CORS

**Redirect URIs (threat #7).** Keycloak treats a trailing `*` in a redirect URI as a prefix match, so
the SPA client's old `http://localhost:5173/*` would hand an authorization code to *any* page on that
origin. Every client in `keycloak/realm-export.json` now lists exact redirect and post-logout URIs
(`taskmanager-spa`: `http://localhost:5173/`, the SPA sends `${origin}/`), exact web origins (no `*` or
`+`), and the public SPA client is code flow + PKCE S256 only: implicit flow, password grant and service
account are off. Checked live against Keycloak: `/`, nothing else (not the bare origin, a sub-path, a
query, a fragment, `https://`, `localhost:51730` or `localhost.evil.com:5173`), and a request without PKCE or with
`response_type=token` is refused. `KeycloakRealmExportTest` fails the build on a wildcard, query,
fragment or dot segment in a redirect URI, a redirect URI over plain http to a non-loopback host or
(for clients with web origins) outside them, an SPA
redirect other than its root `/`, a web origin that fails the CORS origin rule below (so no `*` or `+`),
or a public client that loosens its flows. Another environment adds its own exact URIs; an
existing Keycloak needs the same re-import as above.

**CORS (threat #39).** Only `/api/**` has a CORS policy: origins from `app.cors.allowed-origins` (env
`CORS_ALLOWED_ORIGINS`, default `http://localhost:5173`), no credentials (the SPA sends a Bearer header,
never cookies), methods `GET/POST/PUT/DELETE`, headers `Authorization` and `Content-Type`. Each origin must
be an exact, lower-case `https://host[:port]` (plain `http` only for `localhost`, `127.0.0.1` or `[::1]`,
since anyone who can inject into a plain-http page could use the API with its tokens) — `*`, a pattern
like `https://*.example.com`, a path, user info, a bad port, the scheme's default port (browsers omit
`:443`/`:80` from `Origin`, so it would never match) or `null` fails startup, so a deployment
can't open the API to every site by configuration. `CorsConfigTest` (preflights
for allowed and refused origins, methods and headers, `null` and look-alike origins) and
`CorsOriginValidationTest` cover it.

## 🚦 Rate Limiting

Requests are throttled with [Bucket4j](https://bucket4j.com/) token buckets via a `RateLimitFilter` placed
just after JWT authentication in the security chain. Authenticated requests are keyed per JWT subject; anonymous
requests fall back to the client IP, resolved by Tomcat (`server.forward-headers-strategy=native`). Tomcat honours
`X-Forwarded-For` only from trusted proxies, and **trusts none by default**, so a client can't rotate the header for a
fresh bucket. Behind an ingress, set `TRUSTED_PROXIES` (Helm `config.trustedProxies`) to a regex of its addresses.
Actuator (probes, scrapes) is not rate limited. Each response carries an `X-Rate-Limit-Remaining`
header; exceeded limits return `429 Too Many Requests` with a `Retry-After` header and an RFC 9457 `ProblemDetail`
body, and increment the `rate_limit_exceeded_total` Prometheus counter. That counter is tagged by `key_type`
and a fixed `endpoint` group (`assistant`/`register`/`api`/`other`), never the raw URI, so a throttled caller
can't create a new metric series for every random path it requests.

Buckets live in **Redis** (Bucket4j's Lettuce proxy manager), so the limit is **shared across replicas** —
an in-memory map would let N pods each grant the full limit. Bucket TTLs replace any cleanup job.

If Redis can't be used — down, timing out, or refusing the app's credential — the filter **falls back to
per-instance in-memory buckets with the same limits** (threat #15) rather than failing open: callers still
get `429`, and the costly assistant and registration endpoints keep their stricter buckets. It's weaker
than the shared limit (N replicas allow up to N× each limit) but never unlimited, and the fallback map is
capped so a flood of distinct callers can't exhaust memory: past the cap it drops the fullest buckets down to
a tenth under it (picked with a bounded heap by one request while the others carry on without waiting, up
to a hard limit a tenth over the cap where new keys wait for the trim), so throttled callers stay
throttled, and it's cleared once Redis is back. The fallback warning names the exception class only (a
Redis error can quote a key like `user:<name>`). Registration has its own Redis
bucket (Bucket4j fixes a bucket's limit when its key is created, so it can't share the 60/min one). The
connect and every Redis command time out after 1s, commands are rejected while disconnected, and a request
that finds another one connecting waits up to 1s for it and then shares its connection (so requests at
startup don't split a caller's count onto a fallback bucket). That wait only happens while the first
connection is made, so a hung Redis costs a request thread a second at most, once. Every request served
from a fallback bucket increments `rate_limit_fallback_total{reason}` (`connecting`, `degraded`,
`failure`); alert `RateLimiterConnectFallbacks` fires when `connecting` fallbacks persist for 10m, which
the degraded gauge can't show.
After a failure Redis is skipped for 10s, then a single request retries it while the rest stay on the
fallback, so an outage doesn't add a timeout to every request. Anonymous IPv6 callers are keyed by their
/64, so rotating addresses within it doesn't buy fresh buckets. The `rate_limit_backend_degraded` gauge
is `1` while in fallback (kept accurate without traffic by a 30s background `PING` on a second scheduler
thread, so it never delays the outbox relay; each failure also
counts in `rate_limit_backend_error_total`), and the `RateLimiterDegraded` alert
(`observability/prometheus/rules/rate-limit.rules.yml`, ticket after 5m) makes sure it doesn't go
unnoticed. CI's `alert-rules` job runs `promtool check` and `promtool test` on every rule file.

Limits are configurable in `application.properties`:

```properties
rate-limit.enabled=true
rate-limit.public-requests-per-minute=20          # keyed by IP
rate-limit.authenticated-requests-per-minute=60   # keyed by JWT subject
rate-limit.registration-requests-per-minute=5     # stricter, for /api/v1/users/register
```

## ⚡ Caching

Task lookups use **cache-aside** with Spring Cache over Redis: `findTask` is `@Cacheable`, keyed by
`tenant:owner:id`. Cached reads never reach Postgres, so RLS can't scope them; the tenant in the key
does. Updates and deletes evict the entry **after the transaction commits** (so a concurrent read can't
re-cache the old row), under the task's **actual** owner, since an admin can delete someone else's task.
TTL is configurable
(`cache.tasks.ttl-minutes`), and the cache **fails open** — a Redis outage falls through to the database
instead of erroring. Values are stored as **JSON bound to `TaskDto`**, never Java serialization, so a
value written into Redis by someone else can't be turned into an arbitrary class on read (threat #28);
an unreadable entry is just a logged miss.

## 🔍 Full-text Search

`GET /api/v1/tasks/search?q=…&completed=…` runs a keyword search over task title/description in
**Elasticsearch**, with match **highlighting** and pagination. Results are always **scoped to the
caller's owner and tenant** (Elasticsearch has no row-level security, so isolation is enforced in the
query, mirroring the AI retriever). The tenant filter can't be skipped: `TaskSearchService` is the only
code that queries the index, takes the tenant from the request context rather than its callers, and
adds it to every query's filters — no tenant means no results, not every tenant's. `TenantScopeGuardTest`
fails the build if any other class touches an Elasticsearch API, a search method takes a tenant, or a
cache entry isn't keyed by tenant (threat #29). The index is kept in sync **event-driven** off the Kafka task
stream — `TaskSearchIndexConsumer` upserts/deletes by id (no dual-write, like the embedding consumer)
— so search is a rebuildable derived view. Indexing and querying are **best-effort**: if Elasticsearch
is unavailable the app still runs and search returns empty rather than erroring. This is distinct from
the AI assistant's **semantic** search (pgvector) — keyword/faceted vs. meaning-based.

**Query cost (threat #31).** `q` only ever goes into a `multi_match` (bool_prefix) query, which treats it as
plain words, never into `query_string`. So `*`, `/regex/`, `~` fuzzy operators, `AND/NOT` and `field:` in it
are ordinary text, and a caller can't trigger leading-wildcard or regex scans. `q` is capped at 200
characters (longer is a 400). Each search has a 2s server-side timeout. Past it, Elasticsearch returns
the hits it has collected so far, which fits a search that is best-effort anyway.
`TaskSearchQueryShapeTest` pins the query structure and the timeout. `TaskSearchTest` checks against real
Elasticsearch that `-budget` finds the "budget" task and that `*` and `/.*/` match nothing. As
`query_string` or `simple_query_string` syntax, all three would mean something else.

## 🔑 Kafka Authentication (SASL/SCRAM)

The broker requires **SASL_PLAINTEXT / SCRAM-SHA-512** in both docker-compose and the Terraform/Kubernetes
backing-services module — a plain unauthenticated client can't produce or consume `task-events`. A one-shot
`kafka-init` step (a compose service / a K8s init container) seeds credentials for the app, `kafka-ui`, and
the broker's own inter-broker identity directly into the metadata log at format time
(`kafka-storage.sh format --add-scram`, KIP-900), so there's never a window where the broker serves traffic
unauthenticated. A `StandardAuthorizer` default-denies everyone except those principals (plus `ANONYMOUS`,
needed only for the intra-cluster `CONTROLLER` listener, which is never exposed outside the broker's own pod).

The app's JAAS line (username + password) is **not in the jar**: local dev gets it from
`config/application.properties`, Kubernetes from the app Secret (Helm `secrets.kafkaSaslJaasConfig` is
`required`; GitOps uses the SealedSecret, whose password matches Terraform's `kafka_app_password`).

> Dev credentials (`taskmanager-app` / `taskmanager-secret`, etc.) are plaintext in `docker-compose.yml` and
> `config/application.properties`, same as the other local-dev defaults in this repo. The kind/GitOps
> deploy uses a different, random app password. The broker's `inter-broker` credential is still a fixed
> dev value in Terraform.

## 🔑 Redis & Elasticsearch Authentication

Neither store is open to anything on the network (threats #28 and #30), in docker-compose, the kind
cluster and the tests alike (the tests start them through the same factories and files):

- **Redis** starts through `redis/start-with-acl.sh`, which writes an ACL config (the password never
  appears on a command line): the default user is off, and the app's user `taskmanager-app` may run every command except Redis's
  `@dangerous` category (`FLUSHALL`, `CONFIG`, `KEYS`, `CLIENT LIST`, `DEBUG`, …; `INFO` is kept for the
  health check). Unauthenticated clients get `NOAUTH`, so nobody else can read or plant cache entries,
  reset rate-limit buckets, or clear the password-change attempt counters, and even the app's own
  credential can't wipe or reconfigure Redis. The app's password is `spring.data.redis.password` (env
  `SPRING_DATA_REDIS_PASSWORD`; username `spring.data.redis.username`, default `taskmanager-app`).
- **Elasticsearch** runs with security on. Anonymous requests get `401`, and the built-in `elastic`
  superuser has no password. The app logs in as `taskmanager-app`, a file-realm user created at startup by
  `elasticsearch/start-with-app-user.sh` (password piped in, not passed as an argument) with the
  `taskmanager_app` role from `elasticsearch/roles.yml`:
  read/write/maintain the `tasks` index and read cluster health, nothing else (no other indices, no
  cluster or security administration). The password is `spring.elasticsearch.password`.

Neither password is in the jar: local dev gets them from `config/application.properties` (dev values
matching `docker-compose.yml`), Kubernetes from the app Secret (Helm `secrets.redisPassword` /
`secrets.elasticsearchPassword` are `required`; GitOps uses the SealedSecret, whose values match
Terraform's `redis_password` / `elasticsearch_app_password`). Traffic is still plain HTTP/RESP inside the
cluster (threat #40). `BackingServiceAuthTest` covers the refusals and the role's limits.

> **Upgrade order:** images before 1.1.0 don't send the Redis ACL username from the rate limiter. Roll
> out 1.1.0 or later (every later release qualifies; the version in use is the `image.tag` pinned in
> `argocd/applications/task-manager.yaml`) **before** `terraform apply` secures the kind
> cluster's Redis and Elasticsearch; applied first, rate limiting drops to per-instance limits
> (and `RateLimiterDegraded` fires) until it is running (the cache and search keep working, as `SPRING_DATA_REDIS_USERNAME`/`SPRING_ELASTICSEARCH_USERNAME`
> reach any image).

## 🔒 Security Headers

Every response sets defensive HTTP headers via the Spring Security `headers()` DSL:

- `Strict-Transport-Security` (1 year, includeSubDomains, preload) — emitted over HTTPS
- `X-Content-Type-Options: nosniff`
- `X-Frame-Options: DENY`
- `Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; object-src 'none'; base-uri
  'self'; ...`. No page allows inline scripts. Only Swagger UI's own pages (`/swagger-ui/**`) allow what it
  needs: inline styles, `data:` icons, and a connection to Keycloak's token endpoint for "Authorize".
  `ContentSecurityPolicyTest` pins both policies and fails if a template gains inline script, style or event
  handlers (`th:` forms included). A headless-Chrome run of the login page and Swagger UI showed no CSP violations.
- `Referrer-Policy: strict-origin-when-cross-origin`
- `Permissions-Policy: camera=(), microphone=(), geolocation=()`

## 🍪 CSRF & Filter Chains

Security is split into three `SecurityFilterChain`s, so browser cookies can never authenticate the API:

- **Actuator** (the management port and `/actuator/**`): stateless, no login, not rate limited. Only
  `health`/`info`/`prometheus` are reachable; anything else gets `403`.
- **`/api/**`**: stateless and Bearer-only (JWT resource server, no `oauth2Login`). It never reads or
  creates an HTTP session, so a logged-in browser's `JSESSIONID`, the credential a CSRF attack rides on,
  gets `401` here. CSRF protection is off on this chain only, because it has no cookies to protect.
- **Everything else** (`oauth2Login`, `/dashboard`, `/logout`, Swagger UI): session-based with CSRF **on**.

## ✅ Input Validation

Registration binds a dedicated `UserRegistrationDto` (not the raw entity), preventing mass-assignment of `id`,
`version`, or `roles`. Constraints are enforced with Jakarta Bean Validation:

- **username** — 3–50 chars, letters/digits/`. _ -` only
- **password** — 8–128 chars, requiring upper- and lower-case letters, a digit, and a special character
- **task title / description** — title 1–255 chars, description up to 4000 (also a DB `CHECK` in `V11`), so
  one task can't inflate the outbox, Kafka, Elasticsearch, embeddings or the assistant prompt (threat #54);
  the assistant also caps each retrieved task at 4500 chars

Validation failures return `400 Bad Request` with a per-field `errors` map; duplicate usernames return `409 Conflict`.
Usernames are **global** across tenants: the existence check is a `SECURITY DEFINER` function
(`username_taken`, `V12`) that sees every tenant (the app's own queries only see the caller's, under RLS),
so a name taken in another tenant gets the same `409` as one taken in yours, never a `500` (threat #13).
