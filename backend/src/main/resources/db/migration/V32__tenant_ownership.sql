-- V32: every row of tenant data belongs to exactly one tenant.
--
-- V6 added nullable tenant_id columns that no code ever filled, and five tables that hold
-- tenant data had no such column at all. This migration backfills the column, makes it
-- mandatory, and turns global name uniqueness into uniqueness per tenant.
--
-- Rows without any traceable owner go to the "default" tenant from V6.

-- 1. Inlinable replacement for the PL/pgSQL helper. An unset or malformed setting maps to the
--    all-zero UUID, which matches no tenant.
CREATE OR REPLACE FUNCTION current_tenant_id() RETURNS uuid
    LANGUAGE sql STABLE PARALLEL SAFE
AS $$
    SELECT CASE
        WHEN current_setting('app.tenant_id', true)
             ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
        ELSE '00000000-0000-0000-0000-000000000000'::uuid
    END
$$;

-- 2. Columns that were missing.
ALTER TABLE property_types        ADD COLUMN tenant_id UUID REFERENCES tenants(id);
ALTER TABLE schema_migrations     ADD COLUMN tenant_id UUID REFERENCES tenants(id);
ALTER TABLE validation_rules      ADD COLUMN tenant_id UUID REFERENCES tenants(id);
ALTER TABLE property_lineage      ADD COLUMN tenant_id UUID REFERENCES tenants(id);
ALTER TABLE cdc_dead_letter_queue ADD COLUMN tenant_id UUID REFERENCES tenants(id);

-- 3. Backfill, parents first.
UPDATE object_types SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE data_source_definitions d SET tenant_id = COALESCE(
        (SELECT o.tenant_id FROM object_types o WHERE o.id = d.object_type_id),
        '00000000-0000-0000-0000-000000000001') WHERE d.tenant_id IS NULL;
UPDATE link_types l        SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = l.source_object_type_id AND l.tenant_id IS NULL;
UPDATE ontology_objects x  SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = x.object_type_id AND x.tenant_id IS NULL;
UPDATE object_links x      SET tenant_id = o.tenant_id FROM ontology_objects o WHERE o.id = x.source_id AND x.tenant_id IS NULL;
UPDATE action_types a SET tenant_id = COALESCE(
        (SELECT o.tenant_id FROM object_types o WHERE o.id = a.target_object_type_id),
        '00000000-0000-0000-0000-000000000001') WHERE a.tenant_id IS NULL;
UPDATE action_log x        SET tenant_id = a.tenant_id FROM action_types a WHERE a.id = x.action_type_id AND x.tenant_id IS NULL;
UPDATE sync_result_log x   SET tenant_id = d.tenant_id FROM data_source_definitions d WHERE d.id = x.data_source_id AND x.tenant_id IS NULL;
UPDATE schema_versions x   SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = x.object_type_id AND x.tenant_id IS NULL;
UPDATE object_history x    SET tenant_id = o.tenant_id FROM ontology_objects o WHERE o.id = x.object_id AND x.tenant_id IS NULL;
UPDATE agent_sessions      SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE pending_approvals x SET tenant_id = COALESCE(
        (SELECT s.tenant_id FROM agent_sessions s WHERE s.id = x.session_id),
        '00000000-0000-0000-0000-000000000001') WHERE x.tenant_id IS NULL;
UPDATE agent_audit_log x SET tenant_id = COALESCE(
        (SELECT s.tenant_id FROM agent_sessions s WHERE s.id = x.session_id),
        '00000000-0000-0000-0000-000000000001') WHERE x.tenant_id IS NULL;
UPDATE property_types x    SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = x.object_type_id;
UPDATE schema_migrations x SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = x.object_type_id;
UPDATE validation_rules x  SET tenant_id = o.tenant_id FROM object_types o WHERE o.id = x.object_type_id;
UPDATE property_lineage x  SET tenant_id = o.tenant_id FROM ontology_objects o WHERE o.id = x.object_id;
UPDATE cdc_dead_letter_queue SET tenant_id = '00000000-0000-0000-0000-000000000001';

-- 4. Mandatory, and filled from the session when a statement does not name it. Without a
--    tenant in the session the default is the all-zero UUID, which violates the foreign key.
DO $$
DECLARE
    t text;
BEGIN
    FOR t IN
        SELECT c.table_name FROM information_schema.columns c
          JOIN information_schema.tables b USING (table_schema, table_name)
         WHERE c.table_schema = 'public' AND c.column_name = 'tenant_id' AND b.table_type = 'BASE TABLE'
    LOOP
        EXECUTE format('ALTER TABLE %I ALTER COLUMN tenant_id SET DEFAULT current_tenant_id()', t);
        EXECUTE format('ALTER TABLE %I ALTER COLUMN tenant_id SET NOT NULL', t);
    END LOOP;
END $$;

-- 5. Names are unique per tenant, not globally.
ALTER TABLE object_types            DROP CONSTRAINT object_types_api_name_key;
ALTER TABLE link_types              DROP CONSTRAINT link_types_api_name_key;
ALTER TABLE action_types            DROP CONSTRAINT action_types_api_name_key;
ALTER TABLE data_source_definitions DROP CONSTRAINT data_source_definitions_api_name_key;
ALTER TABLE object_types            ADD CONSTRAINT uq_object_types_tenant_name UNIQUE (tenant_id, api_name);
ALTER TABLE link_types              ADD CONSTRAINT uq_link_types_tenant_name UNIQUE (tenant_id, api_name);
ALTER TABLE action_types            ADD CONSTRAINT uq_action_types_tenant_name UNIQUE (tenant_id, api_name);
ALTER TABLE data_source_definitions ADD CONSTRAINT uq_data_sources_tenant_name UNIQUE (tenant_id, api_name);

CREATE INDEX idx_property_types_tenant   ON property_types(tenant_id);
CREATE INDEX idx_property_lineage_tenant ON property_lineage(tenant_id, changed_at);
CREATE INDEX idx_validation_rules_type   ON validation_rules(object_type_id);
