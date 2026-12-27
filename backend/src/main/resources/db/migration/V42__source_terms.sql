-- What has to be said about a source, and when it is late

ALTER TABLE data_source_definitions
    ADD COLUMN attribution             VARCHAR(500),
    ADD COLUMN terms_url               VARCHAR(1000),
    ADD COLUMN expected_interval_hours INT CHECK (expected_interval_hours > 0),
    -- Since when people know that nothing arrives
    ADD COLUMN overdue_since           TIMESTAMPTZ;

-- Price of the tokens, if the operator has entered prices
ALTER TABLE agent_audit_log ADD COLUMN cost NUMERIC(14, 6);

-- Marks sources that delivered nothing for longer than expected. Each one is returned once, until it delivers again.
CREATE FUNCTION system_mark_overdue_sources(at_time timestamptz)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    UPDATE data_source_definitions d SET overdue_since = at_time FROM tenants t
     WHERE t.id = d.tenant_id AND t.is_active AND d.is_active AND d.overdue_since IS NULL
       AND COALESCE(d.last_synced_at, d.created_at) + d.expected_interval_hours * interval '1 hour' < at_time
    RETURNING d.tenant_id, d.id
$$;
REVOKE ALL ON FUNCTION system_mark_overdue_sources(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_mark_overdue_sources(timestamptz) TO nexo_app;
