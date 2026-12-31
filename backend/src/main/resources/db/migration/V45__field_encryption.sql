-- Encryption of identifying values, see docs/adr/0006-field-encryption.md

CREATE TABLE tenant_keys (
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    version     INT NOT NULL,
    -- The key of the workspace, encrypted with the master key of the installation
    wrapped_key TEXT NOT NULL,
    -- ACTIVE: new values. RETIRING: values are being encrypted again. RETIRED: no value should need it any more.
    status      VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRING', 'RETIRED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- When all stored data was last found to be under this key. NULL: it has to be looked through.
    swept_at    TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, version)
);
CREATE UNIQUE INDEX uq_tenant_keys_active ON tenant_keys(tenant_id) WHERE status = 'ACTIVE';
CALL enable_tenant_rls('tenant_keys');

-- For types with identifying properties, external_id holds a keyed hash, and this the id itself, encrypted
ALTER TABLE object_sources ADD COLUMN external_ref TEXT;
ALTER TABLE pending_links ADD COLUMN other_external_ref TEXT;
ALTER TABLE rejected_records ALTER COLUMN external_id TYPE TEXT;
-- NULL: the content is not encrypted
ALTER TABLE stored_file_chunks ADD COLUMN key_version INT;

-- Finding by index. Under row level security, PostgreSQL uses an index only for operators that are declared leakproof, which @>, @? and && are
-- not: it would read every row of the workspace instead. These functions run without the policy and name the workspace themselves.
-- plpgsql, because it plans a query for the values that are searched. A function in SQL plans it for any values, and then expects so many
-- hits that an index does not seem worth it.
CREATE FUNCTION system_objects_containing(object_type uuid, forms jsonb[]) RETURNS SETOF uuid
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    RETURN QUERY SELECT o.id FROM ontology_objects o WHERE o.tenant_id = current_tenant_id() AND o.object_type_id = object_type AND o.properties @> ANY(forms);
END
$$;
CREATE FUNCTION system_objects_matching(paths jsonpath[]) RETURNS SETOF uuid
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    RETURN QUERY SELECT o.id FROM ontology_objects o WHERE o.tenant_id = current_tenant_id() AND o.properties @? ANY(paths);
END
$$;
CREATE FUNCTION system_objects_sharing_key(object_type uuid, keys text[], except_id uuid, max_rows int) RETURNS SETOF uuid
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    -- Materialized, because a limit makes the planner walk through all objects of the type in the hope to find enough soon
    RETURN QUERY WITH sharing AS MATERIALIZED (
        SELECT o.id AS hit FROM ontology_objects o
         WHERE o.tenant_id = current_tenant_id() AND o.object_type_id = object_type AND o.deleted_at IS NULL AND o.id <> except_id AND o.blocking_keys && keys)
    SELECT hit FROM sharing LIMIT max_rows;
END
$$;
REVOKE ALL ON FUNCTION system_objects_containing(uuid, jsonb[]), system_objects_matching(jsonpath[]), system_objects_sharing_key(uuid, text[], uuid, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_objects_containing(uuid, jsonb[]), system_objects_matching(jsonpath[]), system_objects_sharing_key(uuid, text[], uuid, int) TO nexo_app;
