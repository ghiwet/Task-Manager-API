# 📤 Transactional Outbox and Events

[← Back to the README](../README.md)

Task events aren't sent to Kafka directly (a best-effort send can be lost if the broker is momentarily
down — and here that would mean a task never gets embedded). Instead they use the **outbox pattern**.

Events carry **ids only** — `taskId`, `tenantId`, `eventType`, `timestamp` — never the title, description
or owner (threats #33, #35): they pass through the outbox, Kafka, the dead-letter topic and kafka-ui, none
of which has row-level security. Consumers reload the task from the database (tenant-scoped) when they
need its content, and `V16` stripped the text from events staged before (deleting V15's leftover
`__unresolved__` rows first: V15's `NOT VALID` CHECK rejects updating them). `task-events` and its
dead-letter topic keep events for **7 days**, enforced on the topics at startup
(`spring.kafka.admin.modify-topic-configs`), so events published before they became ids-only age out too.
Segments roll daily so the 7 days isn't stretched by a week-long active segment. Failed events are
dead-lettered to `task-events.DLT` with only the class names of the exception and its cause as headers (no
message or stack trace); a record failing on the dead-letter topic itself is dropped rather than sent to an
undeclared `.DLT.DLT`; and the DLT consumer logs ids, not the record. During a rolling upgrade, pods still on
older code may stage text payloads after `V16` ran; the relay re-serializes every payload through the
ids-only `TaskEvent`, so Kafka still only receives ids, and those outbox rows are pruned after 72h. (This Spring Kafka dead-letters to
`<topic>-dlt` by default, which nothing consumed; `DeadLetterFlowTest` covers the real path.)

```
TaskService.<create|update|delete>  (@Transactional)
  ├── task change      ┐ one atomic DB transaction — both commit, or neither
  └── outbox row       ┘
OutboxRelay  (@Scheduled)  claim unpublished rows (FOR UPDATE SKIP LOCKED) → send to Kafka → mark published
```

- **No lost events** — the event is durably staged with the task change; if Kafka is down the row stays
  unpublished and the relay retries on the next poll (verified by stopping Kafka, creating a task, and
  watching it publish on recovery).
- **Safe concurrent relaying** — `FOR UPDATE SKIP LOCKED` lets multiple instances relay without double-publishing.
- **Tenant-isolated** — outbox rows carry the task's `tenant_id` and the table has RLS (`V14`, relay functions `V15`, threat #21):
  request code can only insert events for its own tenant and can't read any, since payloads hold task
  titles and descriptions (`app_rls` has no SELECT/UPDATE/DELETE grant on it at all). The relay works
  only through owner-run `SECURITY DEFINER` functions that claim pending rows, mark one published, and
  prune on a fixed 72h retention, so no code path can read published history or rewrite arbitrary rows.
  New rows can't carry the `__unresolved__` sentinel tenant.
- **At-least-once** — a crash between send and mark-published may redeliver; consumers are idempotent
  (embedding upsert/delete by deterministic id), so that's safe.
- Published rows are pruned by a scheduled cleanup; `outbox_published_total` / `outbox_publish_failed_total`
  are exposed to Prometheus.
