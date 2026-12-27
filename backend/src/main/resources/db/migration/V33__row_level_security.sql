-- V33: row-level security that applies to the running application.
--
-- PostgreSQL skips policies for superusers and BYPASSRLS roles, and the application used to
-- connect as the bootstrap superuser. It now connects as nexo_app; migrations keep using the
-- owner role. See docs/adr/0001-tenant-isolation.md.

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexo_app') THEN
        -- Without LOGIN: the deployment decides on the password (docker/postgres/init.sh).
        CREATE ROLE nexo_app NOLOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE;
    END IF;
END $$;

GRANT USAGE ON SCHEMA public TO nexo_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO nexo_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO nexo_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO nexo_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO nexo_app;
REVOKE INSERT, UPDATE, DELETE ON plans, connector_catalog FROM nexo_app;
DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON flyway_schema_history FROM nexo_app;
    END IF;
END $$;

-- One policy per tenant table, whatever earlier migrations created.
CREATE OR REPLACE PROCEDURE enable_tenant_rls(tbl regclass)
    LANGUAGE plpgsql
AS $$
DECLARE
    p record;
BEGIN
    FOR p IN SELECT polname FROM pg_policy WHERE polrelid = tbl LOOP
        EXECUTE format('DROP POLICY %I ON %s', p.polname, tbl);
    END LOOP;
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', tbl);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', tbl);
    EXECUTE format('CREATE POLICY tenant_isolation ON %s '
                || 'USING (tenant_id = current_tenant_id()) '
                || 'WITH CHECK (tenant_id = current_tenant_id())', tbl);
END $$;

DO $$
DECLARE
    t regclass;
BEGIN
    FOR t IN
        SELECT a.attrelid::regclass FROM pg_attribute a
          JOIN pg_class c ON c.oid = a.attrelid
         WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
           AND a.attname = 'tenant_id' AND NOT a.attisdropped
    LOOP
        CALL enable_tenant_rls(t);
    END LOOP;
END $$;

-- Background jobs start without a tenant. These functions run with the owner's rights and tell
-- them which rows are due; they return identifiers only. The job then switches to the row's
-- tenant and works under the same policies as a request.
CREATE FUNCTION system_active_data_sources()
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT d.tenant_id, d.id FROM data_source_definitions d
      JOIN tenants t ON t.id = d.tenant_id
     WHERE d.is_active AND t.is_active
$$;

CREATE FUNCTION system_data_source_for_table(source text)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT d.tenant_id, d.id FROM data_source_definitions d
      JOIN tenants t ON t.id = d.tenant_id
     WHERE d.is_active AND t.is_active AND d.source_table = source
$$;

CREATE FUNCTION system_pending_notifications(max_attempts int, max_rows int)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT n.tenant_id, n.id FROM notifications n
     WHERE n.status = 'PENDING' AND n.attempts < max_attempts
     ORDER BY n.created_at LIMIT max_rows
$$;

CREATE FUNCTION system_due_workflow_runs(max_rows int)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT r.tenant_id, r.id FROM workflow_runs r
     WHERE r.status = 'PAUSED' AND r.resume_at <= now()
     ORDER BY r.resume_at LIMIT max_rows
$$;

REVOKE ALL ON PROCEDURE enable_tenant_rls(regclass) FROM PUBLIC;
REVOKE ALL ON FUNCTION system_active_data_sources(), system_data_source_for_table(text),
    system_pending_notifications(int, int), system_due_workflow_runs(int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_active_data_sources(), system_data_source_for_table(text),
    system_pending_notifications(int, int), system_due_workflow_runs(int) TO nexo_app;
