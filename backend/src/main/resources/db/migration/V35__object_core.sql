-- V35: one write path for objects and links, with validation, versions, source records and jobs.

-- Types -------------------------------------------------------------------------------------------

ALTER TABLE object_types
    ADD COLUMN unknown_properties VARCHAR(12) NOT NULL DEFAULT 'REJECT'
        CONSTRAINT ck_object_types_unknown CHECK (unknown_properties IN ('REJECT', 'QUARANTINE'));

ALTER TABLE property_types
    ADD COLUMN enum_values JSONB,
    ADD CONSTRAINT ck_property_types_data_type CHECK (data_type IN ('STRING', 'INTEGER', 'FLOAT', 'DECIMAL',
        'BOOLEAN', 'DATE', 'DATETIME', 'ENUM', 'GEO_POINT', 'JSON', 'ARRAY')),
    ADD CONSTRAINT ck_property_types_enum CHECK (data_type <> 'ENUM' OR jsonb_typeof(enum_values) = 'array');

-- Objects -----------------------------------------------------------------------------------------

ALTER TABLE ontology_objects
    ADD COLUMN version       BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN primary_key   TEXT,
    ADD COLUMN blocking_keys TEXT[] NOT NULL DEFAULT '{}';

CREATE UNIQUE INDEX uq_ontology_objects_primary_key ON ontology_objects(tenant_id, object_type_id, primary_key)
    WHERE deleted_at IS NULL AND primary_key IS NOT NULL;
CREATE INDEX idx_ontology_objects_blocking ON ontology_objects USING gin (blocking_keys) WHERE deleted_at IS NULL;
CREATE INDEX idx_ontology_objects_recent ON ontology_objects(tenant_id, object_type_id, created_at DESC, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX idx_ontology_objects_unembedded ON ontology_objects(tenant_id, object_type_id)
    WHERE deleted_at IS NULL AND embedded_at IS NULL;
DROP INDEX IF EXISTS idx_ontology_objects_active;
DROP INDEX IF EXISTS idx_ontology_objects_type;
-- Both indexes on properties stay: the one with jsonb_path_ops (V30) is faster for filters, and only the
-- general one finds a value anywhere in the document, which an erasure request needs.

-- When several sources describe the same object, the one with the lowest number wins.
ALTER TABLE data_source_definitions ADD COLUMN priority INT NOT NULL DEFAULT 100;

-- What each source last said about an object. An object can have several sources after a merge.
CREATE TABLE object_sources (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id       UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    object_id       UUID NOT NULL REFERENCES ontology_objects(id) ON DELETE CASCADE,
    object_type_id  UUID NOT NULL REFERENCES object_types(id) ON DELETE CASCADE,
    data_source_id  UUID REFERENCES data_source_definitions(id) ON DELETE CASCADE,
    external_id     VARCHAR(500) NOT NULL,
    properties      JSONB NOT NULL DEFAULT '{}',
    first_seen_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_run   UUID,
    -- Set by an erasure: what this source delivers for the object is ignored from then on
    suppressed      BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT uq_object_sources UNIQUE NULLS NOT DISTINCT (tenant_id, object_type_id, data_source_id, external_id)
);
CREATE INDEX idx_object_sources_object ON object_sources(object_id);
CREATE INDEX idx_object_sources_run ON object_sources(data_source_id, last_seen_run);
CALL enable_tenant_rls('object_sources');

INSERT INTO object_sources (tenant_id, object_id, object_type_id, data_source_id, external_id, properties)
SELECT DISTINCT ON (tenant_id, object_type_id, data_source_id, external_id)
       tenant_id, id, object_type_id, data_source_id, external_id, properties
  FROM ontology_objects
 WHERE external_id IS NOT NULL AND deleted_at IS NULL
 ORDER BY tenant_id, object_type_id, data_source_id, external_id, updated_at DESC;
ALTER TABLE ontology_objects DROP COLUMN external_id, DROP COLUMN data_source_id;

-- Records that were not written, with the reason.
CREATE TABLE rejected_records (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id       UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    object_type_id  UUID REFERENCES object_types(id) ON DELETE CASCADE,
    data_source_id  UUID REFERENCES data_source_definitions(id) ON DELETE CASCADE,
    run_id          UUID,
    object_id       UUID REFERENCES ontology_objects(id) ON DELETE CASCADE,
    external_id     VARCHAR(500),
    record          JSONB NOT NULL,
    reasons         JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_rejected_records_source ON rejected_records(tenant_id, data_source_id, created_at DESC);
CALL enable_tenant_rls('rejected_records');

-- Links -------------------------------------------------------------------------------------------

DROP INDEX IF EXISTS idx_object_links_source;
DROP INDEX IF EXISTS idx_object_links_target;
CREATE INDEX idx_object_links_out ON object_links(source_id, link_type_id) INCLUDE (target_id);
CREATE INDEX idx_object_links_in ON object_links(target_id, link_type_id) INCLUDE (source_id);

-- Links whose target has not arrived yet.
CREATE TABLE pending_links (
    id                 UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id          UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    link_type_id       UUID NOT NULL REFERENCES link_types(id) ON DELETE CASCADE,
    source_id          UUID NOT NULL REFERENCES ontology_objects(id) ON DELETE CASCADE,
    target_type_id     UUID NOT NULL REFERENCES object_types(id) ON DELETE CASCADE,
    target_source_id   UUID REFERENCES data_source_definitions(id) ON DELETE CASCADE,
    target_external_id VARCHAR(500) NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_pending_links UNIQUE NULLS NOT DISTINCT
        (link_type_id, source_id, target_type_id, target_source_id, target_external_id)
);
CREATE INDEX idx_pending_links_target ON pending_links(tenant_id, target_type_id, target_external_id);
CALL enable_tenant_rls('pending_links');

-- History, usage ----------------------------------------------------------------------------------

ALTER TABLE object_history
    ADD COLUMN operation      VARCHAR(10) NOT NULL DEFAULT 'UPDATE'
        CONSTRAINT ck_object_history_operation CHECK (operation IN ('CREATE', 'UPDATE', 'DELETE', 'RESTORE')),
    ADD COLUMN object_version BIGINT NOT NULL DEFAULT 1;
CREATE INDEX idx_obj_history_current ON object_history(object_id, valid_from DESC);
DROP INDEX IF EXISTS idx_obj_history_object;

-- Link changes are recorded as "link:<type>"
ALTER TABLE property_lineage ALTER COLUMN property_name TYPE VARCHAR(255);

ALTER TABLE usage_events ADD COLUMN quantity BIGINT NOT NULL DEFAULT 1;

ALTER TABLE plans ADD COLUMN max_requests_per_minute INT NOT NULL DEFAULT 120;
UPDATE plans SET max_requests_per_minute = CASE id WHEN 'STARTER' THEN 300 WHEN 'PRO' THEN 1000
    WHEN 'ENTERPRISE' THEN 5000 ELSE 120 END;

-- The log of erasures must not keep what was erased.
ALTER TABLE gdpr_erasure_log
    DROP COLUMN subject_email,
    DROP COLUMN affected_objects,
    DROP COLUMN audit_events_anonymized,
    ADD COLUMN mode    VARCHAR(10) NOT NULL DEFAULT 'EXACT',
    ADD COLUMN outcome JSONB NOT NULL DEFAULT '{}';
ALTER TABLE gdpr_erasure_log RENAME COLUMN subject_email_hash TO subject_hash;
UPDATE gdpr_erasure_log SET initiated_by = NULL, subject_hash = 'removed';

-- Actions -----------------------------------------------------------------------------------------

ALTER TABLE action_types
    ADD COLUMN operation           VARCHAR(10) NOT NULL DEFAULT 'UPDATE'
        CONSTRAINT ck_action_types_operation CHECK (operation IN ('CREATE', 'UPDATE', 'DELETE')),
    ADD COLUMN allow_self_approval BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE action_log SET status = 'EXECUTED' WHERE status = 'SUCCESS';
ALTER TABLE action_log
    ALTER COLUMN status DROP DEFAULT,
    ADD CONSTRAINT ck_action_log_status
        CHECK (status IN ('PENDING_APPROVAL', 'APPROVED', 'EXECUTED', 'FAILED', 'REJECTED')),
    ADD COLUMN object_version   BIGINT,
    ADD COLUMN session_id       UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
    ADD COLUMN reasoning        TEXT,
    ADD COLUMN decided_by       VARCHAR(255),
    ADD COLUMN decided_at       TIMESTAMPTZ,
    ADD COLUMN decision_comment TEXT;
CREATE INDEX idx_action_log_pending ON action_log(tenant_id, performed_at DESC) WHERE status = 'PENDING_APPROVAL';
-- Proposals of the agent are rows of action_log now; nothing ever wrote to this table
DROP TABLE pending_approvals;

-- Conversation of an agent session as it is sent to the model, including tool calls and results.
CREATE TABLE agent_messages (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    session_id   UUID NOT NULL REFERENCES agent_sessions(id) ON DELETE CASCADE,
    role         VARCHAR(10) NOT NULL CHECK (role IN ('USER', 'ASSISTANT', 'TOOL')),
    content      TEXT NOT NULL,
    tool_calls   JSONB NOT NULL DEFAULT '[]',
    tool_call_id TEXT,
    tool_name    TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_agent_messages_session ON agent_messages(session_id, id);
CALL enable_tenant_rls('agent_messages');
ALTER TABLE agent_sessions DROP COLUMN history;
ALTER TABLE agent_audit_log
    ADD COLUMN performed_by VARCHAR(255),
    ADD COLUMN model        VARCHAR(100),
    ADD COLUMN input_tokens INT,
    ADD COLUMN output_tokens INT,
    DROP COLUMN actions_executed;

-- Duplicate resolution: what a merge moved, so that it can be undone.
ALTER TABLE resolution_decisions
    ADD COLUMN winner_id  UUID,
    ADD COLUMN merge_data JSONB,
    DROP CONSTRAINT IF EXISTS resolution_decisions_match_type_check,
    ADD CONSTRAINT ck_resolution_match_type CHECK (match_type IN ('EXACT', 'FUZZY'));

-- Jobs --------------------------------------------------------------------------------------------

-- Work that follows a change. Rows are written in the transaction of the change, so a job exists if
-- and only if the change was committed.
CREATE TABLE jobs (
    id           UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id    UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    type         VARCHAR(40) NOT NULL,
    dedup_key    VARCHAR(200),
    payload      JSONB NOT NULL DEFAULT '{}',
    status       VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'RUNNING', 'DEAD')),
    attempts     INT NOT NULL DEFAULT 0,
    run_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_until TIMESTAMPTZ,
    last_error   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_jobs_dedup ON jobs(tenant_id, type, dedup_key) WHERE status = 'PENDING' AND dedup_key IS NOT NULL;
CREATE INDEX idx_jobs_due ON jobs(run_at) WHERE status = 'PENDING';
CREATE INDEX idx_jobs_running ON jobs(locked_until) WHERE status = 'RUNNING';
CALL enable_tenant_rls('jobs');

-- Hands due jobs of all tenants to a worker. A job whose worker died becomes due again after its lease.
CREATE FUNCTION system_claim_jobs(max_rows int, lease interval)
    RETURNS TABLE (id uuid, tenant_id uuid, type varchar, payload jsonb, attempts int)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    UPDATE jobs j
       SET status = 'RUNNING', attempts = j.attempts + 1, locked_until = now() + lease
      FROM (SELECT d.id FROM jobs d
             WHERE (d.status = 'PENDING' AND d.run_at <= now())
                OR (d.status = 'RUNNING' AND d.locked_until < now())
             ORDER BY d.run_at LIMIT max_rows FOR UPDATE SKIP LOCKED) due
     WHERE j.id = due.id
    RETURNING j.id, j.tenant_id, j.type, j.payload, j.attempts
$$;

-- Tenants whose objects lack an embedding of the current model.
CREATE FUNCTION system_stale_embeddings(model text)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT DISTINCT o.tenant_id, o.object_type_id FROM ontology_objects o
     WHERE o.deleted_at IS NULL AND (o.embedded_at IS NULL OR o.embedding_model IS DISTINCT FROM model)
$$;
REVOKE ALL ON FUNCTION system_claim_jobs(int, interval), system_stale_embeddings(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_claim_jobs(int, interval), system_stale_embeddings(text) TO nexo_app;

-- Typed access to JSON properties for filters, sorting and aggregation ------------------------------

CREATE FUNCTION jsonb_number(value jsonb) RETURNS numeric
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
AS $$ SELECT CASE WHEN jsonb_typeof(value) = 'number' THEN value::numeric END $$;

CREATE FUNCTION jsonb_text(value jsonb) RETURNS text
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
AS $$ SELECT CASE WHEN jsonb_typeof(value) IN ('string', 'boolean') THEN value #>> '{}' END $$;
