-- Who read which data about people, see docs/access-log.md

CREATE TABLE access_log (
    tenant_id    UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    -- Without gaps: a missing number is a missing entry
    seq          BIGINT NOT NULL,
    at           TIMESTAMPTZ NOT NULL,
    actor        VARCHAR(255) NOT NULL,
    channel      VARCHAR(10) NOT NULL CHECK (channel IN ('UI', 'API_KEY', 'AGENT', 'EXPORT', 'SYSTEM')),
    session_id   UUID,
    operation    VARCHAR(50) NOT NULL,
    object_types TEXT[] NOT NULL,
    -- NULL: not about single objects, but about all of these types
    object_ids   UUID[],
    -- Which classes of properties could be seen
    classes      TEXT[] NOT NULL,
    result_count BIGINT NOT NULL,
    detail       TEXT,
    ip_address   VARCHAR(45),
    request_id   VARCHAR(100),
    -- Each entry confirms the one before it, with a key that is not in the database
    key_version  INT NOT NULL,
    previous     VARCHAR(64) NOT NULL,
    hash         VARCHAR(64) NOT NULL,
    PRIMARY KEY (tenant_id, seq)
);
CREATE INDEX idx_access_log_objects ON access_log USING gin (object_ids);
CREATE INDEX idx_access_log_whole_types ON access_log(tenant_id, seq) WHERE object_ids IS NULL;
CREATE INDEX idx_access_log_actor ON access_log(tenant_id, actor, seq);
CREATE INDEX idx_access_log_time ON access_log(tenant_id, at);
CALL enable_tenant_rls('access_log');

-- Where the chain begins after old entries were removed
CREATE TABLE access_log_starts (
    tenant_id  UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    seq        BIGINT NOT NULL,
    hash       VARCHAR(64) NOT NULL,
    removed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, seq)
);
CALL enable_tenant_rls('access_log_starts');

-- The application can add entries, but neither change nor remove them
REVOKE UPDATE, DELETE, TRUNCATE ON access_log, access_log_starts FROM nexo_app;
REVOKE INSERT ON access_log_starts FROM nexo_app;

-- Entries about some objects, by index: see system_objects_containing
CREATE FUNCTION system_access_log_about(objects uuid[]) RETURNS SETOF bigint
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT l.seq FROM access_log l WHERE l.tenant_id = current_tenant_id() AND l.object_ids && objects
$$;
REVOKE ALL ON FUNCTION system_access_log_about(uuid[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_access_log_about(uuid[]) TO nexo_app;

-- Removes entries of the current workspace that are older than the retention period, except the last one
CREATE FUNCTION system_trim_access_log(before timestamptz) RETURNS bigint
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    workspace uuid := current_tenant_id();
    last_removed bigint;
    removed bigint;
BEGIN
    IF before > now() - interval '30 days' THEN
        RAISE EXCEPTION 'Entries have to be kept for at least 30 days';
    END IF;
    SELECT max(seq) INTO last_removed FROM access_log l
     WHERE l.tenant_id = workspace AND l.at < before AND l.seq < (SELECT max(seq) FROM access_log m WHERE m.tenant_id = workspace);
    IF last_removed IS NULL THEN
        RETURN 0;
    END IF;
    INSERT INTO access_log_starts (tenant_id, seq, hash)
    SELECT tenant_id, seq, hash FROM access_log WHERE tenant_id = workspace AND seq = last_removed;
    DELETE FROM access_log WHERE tenant_id = workspace AND seq <= last_removed;
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN removed;
END $$;
REVOKE ALL ON FUNCTION system_trim_access_log(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_trim_access_log(timestamptz) TO nexo_app;
