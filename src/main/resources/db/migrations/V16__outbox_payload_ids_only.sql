-- Threats #33, #35: task events now carry ids only (TaskEvent: taskId, tenantId, eventType,
-- timestamp). Strip the text from events staged before that, so the remaining outbox rows, and what
-- the relay still publishes from them, hold no titles, descriptions or owners. Consumers reload a
-- task's content from the database (tenant-scoped), so nothing reads these fields.
UPDATE outbox
SET payload = payload - 'title' - 'description' - 'owner' - 'completed'
WHERE payload ?| ARRAY['title', 'description', 'owner', 'completed'];
