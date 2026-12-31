-- V36: data sources with encrypted secrets, a schedule that is kept, a log of runs, uploads, and links.

-- Files -------------------------------------------------------------------------------------------

-- Uploads and exports. The content is stored in chunks, so that neither side holds a file in memory.
CREATE TABLE stored_files (
    id           UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id    UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    purpose      VARCHAR(10) NOT NULL CHECK (purpose IN ('UPLOAD', 'EXPORT')),
    name         VARCHAR(255) NOT NULL,
    content_type VARCHAR(100) NOT NULL,
    size_bytes   BIGINT NOT NULL DEFAULT 0,
    sha256       CHAR(64),
    created_by   VARCHAR(255),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Null while something refers to the file
    expires_at   TIMESTAMPTZ
);
CREATE INDEX idx_stored_files_expiry ON stored_files(expires_at) WHERE expires_at IS NOT NULL;
CALL enable_tenant_rls('stored_files');

CREATE TABLE stored_file_chunks (
    file_id   UUID NOT NULL REFERENCES stored_files(id) ON DELETE CASCADE,
    seq       INT NOT NULL,
    tenant_id UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    content   BYTEA NOT NULL,
    PRIMARY KEY (file_id, seq)
);
CREATE INDEX idx_stored_file_chunks_tenant ON stored_file_chunks(tenant_id);
CALL enable_tenant_rls('stored_file_chunks');

-- Data sources ------------------------------------------------------------------------------------

-- WEBHOOK never had an implementation. PUSH is a source whose records are delivered through the API.
UPDATE data_source_definitions SET connector_type = 'PUSH' WHERE connector_type NOT IN ('JDBC', 'REST_API', 'CSV');
-- A path on the server is no longer read; the file has to be uploaded
UPDATE data_source_definitions SET is_active = FALSE WHERE connector_type = 'CSV' AND NOT config ? 'fileId';
UPDATE data_source_definitions SET is_active = COALESCE(is_active, TRUE), column_mapping = COALESCE(column_mapping, '{}');

ALTER TABLE data_source_definitions
    ADD CONSTRAINT ck_data_sources_type CHECK (connector_type IN ('JDBC', 'REST_API', 'CSV', 'CDC', 'PUSH')),
    ALTER COLUMN is_active SET NOT NULL,
    ALTER COLUMN column_mapping SET NOT NULL,
    -- Null: runs only when someone starts it
    ALTER COLUMN sync_interval_cron DROP DEFAULT,
    ADD COLUMN link_mappings        JSONB NOT NULL DEFAULT '[]',
    ADD COLUMN delete_missing       BOOLEAN NOT NULL DEFAULT TRUE,
    -- Where an incremental load continues
    ADD COLUMN sync_cursor          TEXT,
    ADD COLUMN next_run_at          TIMESTAMPTZ,
    -- Set while an instance works on the source; extended as long as it does
    ADD COLUMN running_until        TIMESTAMPTZ,
    ADD COLUMN consecutive_failures INT NOT NULL DEFAULT 0;
UPDATE data_source_definitions SET next_run_at = now()
 WHERE sync_interval_cron IS NOT NULL AND connector_type IN ('JDBC', 'REST_API', 'CSV');
CREATE INDEX idx_data_sources_due ON data_source_definitions(next_run_at) WHERE is_active AND next_run_at IS NOT NULL;
CREATE UNIQUE INDEX uq_data_sources_table ON data_source_definitions(tenant_id, source_table) WHERE source_table IS NOT NULL;

-- One row per run
ALTER TABLE sync_result_log RENAME TO sync_runs;
ALTER TABLE sync_runs RENAME COLUMN objects_created TO created;
ALTER TABLE sync_runs RENAME COLUMN objects_updated TO updated;
ALTER TABLE sync_runs RENAME COLUMN objects_failed TO rejected;
UPDATE sync_runs SET created = COALESCE(created, 0), updated = COALESCE(updated, 0), rejected = COALESCE(rejected, 0);
ALTER TABLE sync_runs
    DROP COLUMN objects_synced,
    ALTER COLUMN started_at DROP NOT NULL,
    ALTER COLUMN created SET NOT NULL, ALTER COLUMN updated SET NOT NULL, ALTER COLUMN rejected SET NOT NULL,
    ADD COLUMN requested_by    VARCHAR(255),
    ADD COLUMN options         JSONB NOT NULL DEFAULT '{}',
    ADD COLUMN created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN records_read    INT NOT NULL DEFAULT 0,
    ADD COLUMN unchanged       INT NOT NULL DEFAULT 0,
    ADD COLUMN deleted         INT NOT NULL DEFAULT 0,
    ADD COLUMN ignored_columns JSONB NOT NULL DEFAULT '[]',
    ADD CONSTRAINT ck_sync_runs_status CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCESS', 'PARTIAL', 'FAILED')),
    DROP CONSTRAINT sync_result_log_data_source_id_fkey,
    ADD CONSTRAINT sync_runs_data_source_id_fkey FOREIGN KEY (data_source_id)
        REFERENCES data_source_definitions(id) ON DELETE CASCADE;
CREATE UNIQUE INDEX uq_sync_runs_queued ON sync_runs(data_source_id) WHERE status = 'QUEUED';

DROP FUNCTION system_active_data_sources();
DROP FUNCTION system_data_source_for_table(text);

-- Hands data sources whose time has come to an instance. While its lease lasts, no other one gets them.
CREATE FUNCTION system_claim_syncs(at_time timestamptz, max_rows int, lease interval)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    UPDATE data_source_definitions d SET running_until = at_time + lease
      FROM (SELECT s.id FROM data_source_definitions s JOIN tenants t ON t.id = s.tenant_id
             WHERE s.is_active AND t.is_active AND s.next_run_at <= at_time
               AND (s.running_until IS NULL OR s.running_until < at_time)
             ORDER BY s.next_run_at LIMIT max_rows FOR UPDATE OF s SKIP LOCKED) due
     WHERE d.id = due.id
    RETURNING d.tenant_id, d.id
$$;
REVOKE ALL ON FUNCTION system_claim_syncs(timestamptz, int, interval) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_claim_syncs(timestamptz, int, interval) TO nexo_app;

-- Links -------------------------------------------------------------------------------------------

-- The source that created a link. Only this source removes it again when the reference is gone.
ALTER TABLE object_links ADD COLUMN data_source_id UUID REFERENCES data_source_definitions(id) ON DELETE SET NULL;
CREATE INDEX idx_object_links_data_source ON object_links(data_source_id) WHERE data_source_id IS NOT NULL;

-- A record can refer to the other end from either side of the link
ALTER TABLE pending_links RENAME COLUMN source_id TO object_id;
ALTER TABLE pending_links RENAME COLUMN target_type_id TO other_type_id;
ALTER TABLE pending_links RENAME COLUMN target_source_id TO other_source_id;
ALTER TABLE pending_links RENAME COLUMN target_external_id TO other_external_id;
ALTER TABLE pending_links
    ADD COLUMN incoming       BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN data_source_id UUID REFERENCES data_source_definitions(id) ON DELETE CASCADE,
    DROP CONSTRAINT uq_pending_links,
    ADD CONSTRAINT uq_pending_links UNIQUE NULLS NOT DISTINCT
        (link_type_id, object_id, incoming, other_type_id, other_source_id, other_external_id);
CREATE INDEX idx_pending_links_object ON pending_links(object_id);

-- Catalog -----------------------------------------------------------------------------------------

-- What can be configured, with the fields a form needs. Entries without an implementation are hidden.
ALTER TABLE connector_catalog ADD COLUMN connector_type VARCHAR(20);
UPDATE connector_catalog SET is_available = FALSE;
UPDATE connector_catalog SET is_available = TRUE, connector_type = 'JDBC', description = 'Tables and queries of a PostgreSQL database',
       config_schema = '{"fields": [
         {"name": "url", "label": "Address", "required": true, "placeholder": "jdbc:postgresql://host:5432/database"},
         {"name": "username", "label": "User", "required": true},
         {"name": "password", "label": "Password", "secret": true},
         {"name": "table", "label": "Table", "placeholder": "public.customers"},
         {"name": "query", "label": "Query instead of a table", "multiline": true},
         {"name": "idColumn", "label": "Column with a stable id", "required": true},
         {"name": "cursorColumn", "label": "Column with the time of the last change (for incremental loads)"}]}'
 WHERE id = 'postgresql';
INSERT INTO connector_catalog (id, display_name, category, description, icon, auth_type, config_schema, is_available, connector_type) VALUES
('rest', 'REST API', 'API', 'JSON from an HTTP address, with paging', 'globe', 'API_KEY', '{"fields": [
         {"name": "url", "label": "Address", "required": true, "placeholder": "https://api.example.com/customers"},
         {"name": "authToken", "label": "Bearer token", "secret": true},
         {"name": "dataPath", "label": "Path to the list in the answer", "placeholder": "$.data"},
         {"name": "idField", "label": "Field with a stable id", "required": true}]}', TRUE, 'REST_API'),
('csv', 'CSV file', 'FILE', 'An uploaded file with a header line', 'file', 'NONE', '{"fields": [
         {"name": "fileId", "label": "File", "required": true, "upload": true},
         {"name": "delimiter", "label": "Separator", "placeholder": ","},
         {"name": "idColumn", "label": "Column with a stable id", "required": true}]}', TRUE, 'CSV'),
('push', 'Push', 'API', 'Records that another system sends to the batch API', 'upload', 'API_KEY', '{"fields": []}', TRUE, 'PUSH'),
('cdc', 'Change data capture', 'DATABASE', 'Changes of a database table as they happen; the operator sets up the stream', 'activity', 'NONE', '{"fields": [
         {"name": "idColumn", "label": "Column with a stable id", "required": true}]}', TRUE, 'CDC');
