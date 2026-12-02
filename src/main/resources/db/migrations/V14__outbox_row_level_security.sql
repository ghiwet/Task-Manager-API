-- Threat #21: outbox payloads hold task titles and descriptions, so app_rls must not read other
-- tenants' events. Request code may only stage rows for its own tenant; the relay reaches every
-- tenant's rows only through the owner-run functions below, which expose just what it needs.

ALTER TABLE outbox ADD COLUMN tenant_id VARCHAR(255);

-- Backfill from the payload, then from the task itself. A row attributable to no tenant can't be
-- applied by any consumer (each binds the event's tenant), so it is dropped rather than blocking
-- the migration.
UPDATE outbox SET tenant_id = payload->>'tenantId' WHERE tenant_id IS NULL;
UPDATE outbox o SET tenant_id = t.tenant_id
    FROM tasks t
    WHERE o.tenant_id IS NULL AND o.aggregate_type = 'task' AND o.aggregate_id = t.id::text;
DELETE FROM outbox WHERE tenant_id IS NULL OR tenant_id = '__unresolved__';

ALTER TABLE outbox ALTER COLUMN tenant_id SET NOT NULL;
-- Same backstop V10 gives every other tenant table (threat #52).
ALTER TABLE outbox ADD CONSTRAINT chk_outbox_tenant_resolved CHECK (tenant_id <> '__unresolved__');

ALTER TABLE outbox ENABLE ROW LEVEL SECURITY;
CREATE POLICY outbox_stage_own_tenant ON outbox FOR INSERT
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));
REVOKE SELECT, UPDATE, DELETE ON outbox FROM app_rls;

-- Relay functions run as the table owner (RLS doesn't apply to it). No caller-chosen predicates:
-- they claim pending rows, mark one row published, and prune on a fixed retention.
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
