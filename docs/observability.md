# 🔭 Observability

[← Back to the README](../README.md)

Local dashboards, distributed tracing, and SLOs with burn-rate alerting. The observability stack runs in
docker-compose only; the kind/GitOps deploy doesn't include it.

## 🖥️ Local dashboards

| What | URL |
|---|---|
| Grafana (metrics, traces in **Explore → Tempo**, SLO dashboard) | http://localhost:3000 (admin/admin) |
| Prometheus | http://localhost:9090 |
| Alertmanager | http://localhost:9093 |
| Tempo (queried through Grafana; OTLP in on `:4318`) | http://localhost:3200 |
| kafka-ui (read-only, behind a login; events hold ids only) | http://localhost:8083 (admin/kafka-ui-dev) |

```bash
docker compose up -d prometheus alertmanager grafana tempo   # just the observability stack
```

> If Grafana's datasources look broken after an upgrade: they're provisioned with fixed UIDs, so remove an
> older `grafana_data` volume once (`docker compose down -v`, which also drops the other volumes).

> **Local only (threat #36).** Compose publishes every port on `127.0.0.1`: these UIs have no real login, and
> the data stores' dev credentials are committed, so on a LAN they would protect nothing. Containers and kind
> pods still reach them through `host.docker.internal`; other machines can't. `AdminAccessTest` fails on any
> other binding.

## 🔭 Distributed Tracing

The **Micrometer Observation API**, bridged to **OpenTelemetry**, exports spans over **OTLP/HTTP** to
**Grafana Tempo**. One request is one trace, across the Kafka boundary too:

```
HTTP POST /api/v1/tasks  (server span)
  ├── Spring Security  (filter chain, authn, authz)
  ├── JDBC             (connection, query)
  ├── task-events send     (Kafka producer span)
  └── task-events process  (Kafka consumer span, same trace via the propagated traceparent)
```

- HTTP, RestClient and JDBC spans are automatic (JDBC via
  [`datasource-micrometer`](https://github.com/jdbc-observations/datasource-micrometer)); Kafka spans come from
  `spring.kafka.template.observation-enabled` and `spring.kafka.listener.observation-enabled`.
- Every log line carries `traceId`/`spanId`. In Grafana, find traces under **Explore → Tempo**, e.g.
  `{ name = "http post /api/v1/tasks" }`.
- Only traces go over OTLP; metrics stay on Prometheus (`management.otlp.metrics.export.enabled=false`).
- **Kubernetes:** the chart deploys no collector, so `config.otlpTracingEndpoint` defaults to empty and turns
  export off. Point it at a collector (e.g. `http://tempo:4318/v1/traces`) to export.

```properties
management.tracing.sampling.probability=${TRACING_SAMPLING_PROBABILITY:1.0}  # all in dev; Helm sets 0.1
management.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces
```

**No task text in logs or spans (threat #35).** Both live outside row-level security, so:

- events carry ids only (see [Events](events.md)), and consumers log ids;
- SQL bind values, query logging and Spring AI prompt/completion capture are pinned off
  (`PinnedCapturePropertiesTest` fails if an upgrade renames a pinned key);
- `SensitiveObservationFilter` strips content-bearing attributes (vector query text, prompts, completions
  and similar) before any handler sees them;
- `RedactingSpanExporter` exports exceptions as their type only, since errors reach the span before any
  filter runs;
- exceptions are logged by class, and PostgreSQL's row-quoting error detail stays out of messages
  (`logServerErrorDetail=false`);
- HTTP spans record the path, not the query string.

Proof: `SensitiveDataLeakTest` pushes unique secret text through create, update, search, the relay, the
consumers and a database error, and fails if it appears in any log line or observation.

## 📊 SLOs & Alerting

Two SLOs on the API from `http_server_requests`, alerted on **error-budget burn rate**:

| SLO | Target | Error budget |
|-----|--------|--------------|
| **Availability**: non-5xx API responses | 99.5% | 0.5% |
| **Latency**: API requests under 300ms (excluding the assistant) | 95% | 5% |

`observability/prometheus/rules/slo.rules.yml` has recording rules (the SLIs over 5m/30m/1h/6h) and
multi-window burn-rate alerts: a **page** at ≥14.4× over 1h *and* 5m, a **ticket** at ≥6× over 6h *and* 30m.
Alertmanager routes by `severity`, and a fast-burn page suppresses the same SLO's ticket. A provisioned
Grafana dashboard shows the SLIs, the remaining error budget and the burn rates.

Every rule file is unit-tested with `promtool` in CI's `alert-rules` job; locally:

```bash
docker run --rm --entrypoint sh -v "$PWD/observability/prometheus/rules:/rules:ro" \
  prom/prometheus:v3.16.0@sha256:e04987641b57704f408e31f6373ba4138ecf27cb4a165d24aabb6c38fddd0f06 \
  -c 'promtool check rules /rules/*.rules.yml && promtool test rules /rules/*.rules.test.yml'
```
