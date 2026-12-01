-- Threat #21: the outbox had no RLS, so any code running as app_rls could read every tenant's staged
-- events (task titles and descriptions). Rows now carry their tenant. Request code may only insert
-- events for its own tenant; reading, marking published and pruning need relay mode, which only the
-- relay switches on (SET LOCAL app.outbox_relay = 'on', so it ends with the relay's transaction).

ALTER TABLE outbox ADD COLUMN tenant_id VARCHAR(255);
UPDATE outbox SET tenant_id = payload->>'tenantId' WHERE tenant_id IS NULL;
ALTER TABLE outbox ALTER COLUMN tenant_id SET NOT NULL;

ALTER TABLE outbox ENABLE ROW LEVEL SECURITY;

CREATE POLICY outbox_stage_own_tenant ON outbox FOR INSERT
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

CREATE POLICY outbox_relay ON outbox FOR ALL
    USING (current_setting('app.outbox_relay', true) = 'on')
    WITH CHECK (current_setting('app.outbox_relay', true) = 'on');
