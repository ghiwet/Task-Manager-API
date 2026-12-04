-- Threats #33, #35: task events now carry ids only (TaskEvent: taskId, tenantId, eventType,
-- timestamp). Strip the text from events staged before that, so the remaining outbox rows, and what
-- the relay still publishes from them, hold no titles, descriptions or owners. Consumers reload a
-- task's content from the database (tenant-scoped), so nothing reads these fields.

-- '__unresolved__' rows go first: V15 marked them all published (no consumer can apply them) and its
-- NOT VALID CHECK rejects any UPDATE of them, so the UPDATE below would fail on one still awaiting the
-- 72h prune. Deleting them also drops their text now rather than at the prune.
DELETE FROM outbox WHERE tenant_id = '__unresolved__';

UPDATE outbox
SET payload = payload - 'title' - 'description' - 'owner' - 'completed'
WHERE payload ?| ARRAY['title', 'description', 'owner', 'completed'];
