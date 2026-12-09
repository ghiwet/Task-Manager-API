# 📤 Transactional Outbox and Events

[← Back to the README](../README.md)

Task changes publish events to Kafka through the **outbox pattern**, not a direct send, which could be lost
while the broker is down (and a lost event means a task never reaches the search index or the assistant).

```
TaskService.<create|update|delete>  (@Transactional)
  ├── task change      ┐ one database transaction: both commit, or neither
  └── outbox row       ┘
OutboxRelay  (@Scheduled)  claim unpublished rows (FOR UPDATE SKIP LOCKED) → send to Kafka → mark published
```

- **No lost events.** The event is staged with the change, so both commit or neither
  (`OutboxAtomicityTest`); events reach Kafka (`TaskEventIntegrationTest`). If Kafka is down the row stays
  unpublished and the relay retries on its next poll (checked live by stopping Kafka; no automated test).
- **At-least-once.** A crash between sending and marking may resend an event; consumers are idempotent, so
  that's safe. `FOR UPDATE SKIP LOCKED` lets several instances relay without double-publishing.
- **Ids only (threats #33, #35).** Events carry `taskId`, `tenantId`, `eventType` and `timestamp`, never task
  text, because they pass through the outbox, Kafka, the dead-letter topic and kafka-ui, none of which has
  row-level security. Consumers reload the task from Postgres under the event's tenant. The relay
  re-serializes every payload through the ids-only `TaskEvent`, so even a row staged by older code during a
  rolling upgrade reaches Kafka without text.
- **Tenant-isolated outbox (threat #21).** Request code may only insert events for its own tenant and can't
  read the table. The relay works only through owner-run `SECURITY DEFINER` functions that claim pending
  rows, mark one published and prune published rows after 72h. Proof: `OutboxTenantIsolationTest`.
- **Dead letters.** An event that keeps failing goes to `task-events.DLT`, with only the exception's class
  names as headers (no message or stack trace, which can hold SQL or task text); a record failing on the
  dead-letter topic itself is dropped, and the DLT consumer logs ids only. Proof: `DeadLetterFlowTest`,
  `DeadLetterHeadersTest`.
- **Retention.** `task-events` and the dead-letter topic keep events 7 days with daily segments, re-applied
  at every startup so a broker-wide change can't extend it; this also ages out events published before
  they became ids-only. Proof: `DeadLetterTopicRetentionTest`.
- **Metrics.** `outbox_published_total` and `outbox_publish_failed_total`.
