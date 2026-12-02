-- Threat #21 follow-up: V14's relay mode was a custom setting any app_rls session could switch on, so
-- it was no boundary. app_rls now keeps only INSERT (V14's own-tenant policy) and the relay goes
-- through the owner-run functions below, which take no caller-chosen predicates: claim pending rows,
-- mark one row published, prune on a fixed retention. Nothing is deleted here: every outbox row has
-- carried its tenant in the payload since V7 (TaskEvent.tenantId predates the outbox), so V14's
-- backfill already attributed them all.

DROP POLICY outbox_relay ON outbox;
REVOKE SELECT, UPDATE, DELETE ON outbox FROM app_rls;

-- Older pending rows in the '__unresolved__' sentinel tenant are kept but marked published: no
-- consumer can apply them (V10 forbids sentinel rows in the tables they read and write), so relaying
-- them only produces failures. Done before the CHECK, which also applies to updated rows.
UPDATE outbox SET published_at = now() WHERE tenant_id = '__unresolved__' AND published_at IS NULL;

-- Same backstop V10 gives every other tenant table (threat #52); NOT VALID so older rows still migrate.
ALTER TABLE outbox
    ADD CONSTRAINT chk_outbox_tenant_resolved CHECK (tenant_id <> '__unresolved__') NOT VALID;

CREATE FUNCTION outbox_claim_batch(batch_size INTEGER) RETURNS SETOF outbox
    LANGUAGE sql
    SECURITY DEFINER
    SET search_path = public, pg_temp
AS $$
    SELECT * FROM outbox
    WHERE published_at IS NULL
    ORDER BY created_at
    LIMIT least(batch_size, 500)
    FOR UPDATE SKIP LOCKED
$$;

CREATE FUNCTION outbox_mark_published(event_id UUID) RETURNS BOOLEAN
    LANGUAGE sql
    SECURITY DEFINER
    SET search_path = public, pg_temp
AS $$
    WITH marked AS (
        UPDATE outbox SET published_at = now()
        WHERE id = event_id AND published_at IS NULL
        RETURNING 1
    )
    SELECT EXISTS (SELECT 1 FROM marked)
$$;

CREATE FUNCTION outbox_prune_published() RETURNS INTEGER
    LANGUAGE sql
    SECURITY DEFINER
    SET search_path = public, pg_temp
AS $$
    WITH pruned AS (
        DELETE FROM outbox
        WHERE published_at IS NOT NULL AND published_at < now() - interval '72 hours'
        RETURNING 1
    )
    SELECT count(*)::integer FROM pruned
$$;

REVOKE ALL ON FUNCTION outbox_claim_batch(INTEGER) FROM PUBLIC;
REVOKE ALL ON FUNCTION outbox_mark_published(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION outbox_prune_published() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION outbox_claim_batch(INTEGER) TO app_rls;
GRANT EXECUTE ON FUNCTION outbox_mark_published(UUID) TO app_rls;
GRANT EXECUTE ON FUNCTION outbox_prune_published() TO app_rls;
