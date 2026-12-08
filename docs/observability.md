# 🔭 Observability

[← Back to the README](../README.md)

Local dashboards, distributed tracing, and SLOs with burn-rate alerting.

## 🖥️ Local dashboards

### 📊 Kafka UI
`http://localhost:8083` (admin/kafka-ui-dev) — local debugging only: bound to localhost, behind a login form,
and read-only (threat #33). Task events carry ids only, so no task content is visible.

> **Local only (threat #36).** Compose publishes **every** port on `127.0.0.1`. The UIs have no real login
> (Prometheus, Alertmanager, Tempo and its OTLP receivers, Grafana's dev `admin/admin`, Adminer, kafka-ui,
> Keycloak's dev console), and the data stores' dev credentials are committed to this repo, so on a LAN
> they would protect nothing. Other machines on your network can't reach any of them. Containers and
> kind pods still can, via `host.docker.internal`. `AdminAccessTest` fails if a service publishes a port
> on another interface or uses host networking. This stops other machines, not other processes on yours:
> anything local can still use these dev services. The kind/GitOps deploy doesn't run the observability
> stack at all.

### 📈 Prometheus
`http://localhost:9090`

### 📉 Grafana
`http://localhost:3000` (admin/admin) — pre-provisioned dashboard with JVM, HTTP, task operations, Kafka events, and DB pool metrics. Traces are in **Explore → Tempo**.

### 🔭 Tempo (traces)
`http://localhost:3200` (queried through Grafana; spans are sent here via OTLP on `:4318`)

> Upgrading an existing stack? The Grafana datasources are provisioned with fixed UIDs. If you ran an
> earlier version, recreate the Grafana volume once (`docker compose down -v`, or remove the
> `grafana_data` volume) so the new UIDs provision cleanly.


## 🔭 Distributed Tracing

Requests are traced with the **Micrometer Observation API** bridged to **OpenTelemetry**, exporting spans
over **OTLP/HTTP** to **Grafana Tempo**. A single request becomes one trace that follows the work across
every layer — and across the Kafka boundary:

```
HTTP POST /api/v1/tasks  (server span)
  ├── Spring Security  (filter chain, authn, authz)
  ├── JDBC             (connection, query, generated-keys)
  ├── task-events send     (Kafka producer span)
  └── task-events process  (Kafka consumer span — same trace via propagated context)
```

- **HTTP, RestClient, JDBC** spans are auto-instrumented; JDBC query spans come from
  [`datasource-micrometer`](https://github.com/jdbc-observations/datasource-micrometer).
- **Kubernetes:** the Helm chart deploys no collector (Tempo is compose-only), so `config.otlpTracingEndpoint`
  defaults to empty and the chart turns OTLP export off; log lines still carry `traceId`/`spanId`. Point it
  at a collector (e.g. `http://tempo:4318/v1/traces`) to export.
- **Kafka propagation** is enabled by observation on the producer template and listener container
  (`spring.kafka.template.observation-enabled` / `spring.kafka.listener.observation-enabled`), so the
  consumer span joins the producer's trace via W3C `traceparent` headers.
- **Log correlation** — every log line includes `traceId`/`spanId`, and Grafana's Tempo datasource links
  spans back to Prometheus metrics for the same service.

Configurable in `application.properties`:

```properties
spring.application.name=task-manager-api
management.tracing.sampling.probability=${TRACING_SAMPLING_PROBABILITY:1.0}  # all in dev; Helm sets 0.1
management.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces
```

**No user content in logs or spans** (threat #35) — both live outside row-level security, so:
- task events carry **ids only** (see [Events](events.md)), and consumers log ids, never text;
- SQL bind values, query logging, and Spring AI prompt/completion/query-response capture are off
  (the defaults, pinned in `application.properties` so an upgrade can't turn them on);
- `SensitiveObservationFilter` strips content-bearing span attributes — Spring AI's vector query text and
  owner filter, plus any key whose name says it holds content (`prompt`, `completion`, `content`,
  `text`, `messages`, `params`, also as `-`/camelCase segments; metadata like `content-type` is kept,
  and metric tags are only stripped when exactly known) before any handler sees them;
- `RedactingSpanExporter` wraps every span exporter so exceptions leave as their type only (no message,
  stack trace or status description) — the tracer records errors on the span as they happen, before any
  observation filter runs, so this is done at export;
- consumers and the outbox relay log an exception's class, not its message (an Elasticsearch or provider
  error can echo a document or prompt);
- PostgreSQL's error detail (`Failing row contains (...)` quotes the row) is kept out of exception
  messages and logs (PgJDBC `logServerErrorDetail=false`);
- `PinnedCapturePropertiesTest` fails if a pinned capture switch is renamed by an upgrade (Spring Boot
  silently ignores unknown keys);
- HTTP spans record the path, not the query string, so search terms aren't captured;
- deployments sample 10% of traces (Helm `config.tracingSamplingProbability`).

`SensitiveDataLeakTest` pushes a task with unique secret text through create, update, search, the outbox
relay and the consumers, plus a database constraint error, and fails if that text appears in the captured
logs or any observation (key values or errors).

**View traces:** Grafana → Explore → **Tempo** datasource → search (e.g. `{ name = "http post /api/v1/tasks" }`).
Metrics stay on the Prometheus pipeline; only traces go to Tempo.

> Note: tracing is wired via `spring-boot-starter-opentelemetry`. The starter also brings an OTLP metrics
> registry, so metrics are kept on the Prometheus pipeline with `management.otlp.metrics.export.enabled=false`.

## 📊 SLOs & Alerting

Two SLOs are defined on the API from Spring Boot's `http_server_requests` metric, with alerting on
**error-budget burn rate** (the Google SRE approach) rather than raw error rate:

| SLO | Target | Error budget |
|-----|--------|--------------|
| **Availability** — non-5xx API responses | 99.5% | 0.5% |
| **Latency** — API requests < 300ms (excl. the assistant) | 95% | 5% |

`observability/prometheus/rules/slo.rules.yml` holds Prometheus **recording rules** (the SLIs over
5m/30m/1h/6h windows) and **multi-window, multi-burn-rate alerts**: a **page** on a fast burn (≥14.4×
over 1h *and* 5m — ~2% of the 30-day budget in an hour) and a **ticket** on a slow burn (≥6× over 6h
*and* 30m). The rules are unit-tested with `promtool test rules` (`*.test.yml`, run by CI's `alert-rules`
job), so alert logic is verified without waiting for real traffic:

```bash
docker run --rm --entrypoint promtool -v "$PWD/observability/prometheus/rules:/rules" \
  prom/prometheus:v3.4.1 test rules /rules/slo.rules.test.yml /rules/rate-limit.rules.test.yml
```

**Alertmanager** (`:9093`) routes by `severity` (page/ticket) with an inhibit rule so a fast-burn page
suppresses the same SLO's slow-burn ticket; receivers are UI-only locally (wire Slack/PagerDuty for a
real environment). A provisioned **Grafana SLO dashboard** ("Task Manager — SLOs & Error Budgets") shows
the SLIs, 30-day error budget remaining, and burn-rate panels with the 6×/14.4× thresholds drawn in.

```bash
docker compose up -d prometheus alertmanager grafana
# Prometheus alerts → http://localhost:9090/alerts   ·   Alertmanager → http://localhost:9093
# Grafana SLO dashboard → http://localhost:3000  (admin/admin)
```
