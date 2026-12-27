-- V37: workflows with triggers, retries and cancellation; notifications per person and event;
-- quality scans, exports and imports in the background.

-- Workflows ---------------------------------------------------------------------------------------

-- Nothing but MANUAL ever started a workflow
UPDATE workflows SET trigger_type = 'MANUAL' WHERE trigger_type NOT IN
    ('OBJECT_CREATED', 'OBJECT_UPDATED', 'OBJECT_DELETED', 'LINK_CREATED', 'LINK_DELETED', 'SCHEDULE');
UPDATE workflows SET trigger_type = 'MANUAL' WHERE trigger_type = 'SCHEDULE' AND NOT trigger_config ? 'cron';
UPDATE workflows SET is_active = COALESCE(is_active, TRUE), trigger_config = COALESCE(trigger_config, '{}');
ALTER TABLE workflows
    ADD CONSTRAINT ck_workflows_trigger CHECK (trigger_type IN
        ('MANUAL', 'OBJECT_CREATED', 'OBJECT_UPDATED', 'OBJECT_DELETED', 'LINK_CREATED', 'LINK_DELETED', 'SCHEDULE')),
    ALTER COLUMN is_active SET NOT NULL,
    ALTER COLUMN trigger_config SET NOT NULL,
    ADD COLUMN created_by  VARCHAR(255),
    ADD COLUMN updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN next_run_at TIMESTAMPTZ;
UPDATE workflows w SET name = left(w.name, 240) || ' (' || left(w.id::text, 8) || ')'
 WHERE EXISTS (SELECT 1 FROM workflows o WHERE o.tenant_id = w.tenant_id AND o.name = w.name AND o.id < w.id);
CREATE UNIQUE INDEX uq_workflows_name ON workflows(tenant_id, name);
CREATE INDEX idx_workflows_trigger ON workflows(tenant_id, trigger_type) WHERE is_active;
CREATE INDEX idx_workflows_due ON workflows(next_run_at) WHERE is_active AND next_run_at IS NOT NULL;

UPDATE workflow_runs SET status = 'FAILED', error_message = 'Stopped by an update of the platform', finished_at = now()
 WHERE status NOT IN ('COMPLETED', 'FAILED');
DROP INDEX IF EXISTS idx_workflow_runs_resume_due;
DROP FUNCTION system_due_workflow_runs(int);
ALTER TABLE workflow_runs
    DROP CONSTRAINT workflow_runs_workflow_id_fkey,
    ADD CONSTRAINT workflow_runs_workflow_id_fkey FOREIGN KEY (workflow_id) REFERENCES workflows(id) ON DELETE CASCADE,
    ADD CONSTRAINT ck_workflow_runs_status CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    ALTER COLUMN status SET DEFAULT 'QUEUED',
    ALTER COLUMN started_at DROP DEFAULT,
    ALTER COLUMN step_results SET NOT NULL,
    -- The steps as they were when the run started; a later change of the workflow does not affect it
    ADD COLUMN steps      JSONB NOT NULL DEFAULT '[]',
    ADD COLUMN attempt    INT NOT NULL DEFAULT 0,
    -- How many workflows led to this run one after the other
    ADD COLUMN depth      INT NOT NULL DEFAULT 0,
    ADD COLUMN created_by VARCHAR(255),
    ADD COLUMN created_at TIMESTAMPTZ NOT NULL DEFAULT now();
UPDATE workflow_runs SET created_at = COALESCE(started_at, now());
CREATE INDEX idx_workflow_runs_recent ON workflow_runs(workflow_id, created_at DESC);

CREATE FUNCTION system_due_workflows(at_time timestamptz, max_rows int)
    RETURNS TABLE (tenant_id uuid, id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    SELECT w.tenant_id, w.id FROM workflows w JOIN tenants t ON t.id = w.tenant_id
     WHERE w.is_active AND t.is_active AND w.next_run_at <= at_time ORDER BY w.next_run_at LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION system_due_workflows(timestamptz, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_due_workflows(timestamptz, int) TO nexo_app;

-- Notifications -----------------------------------------------------------------------------------

DROP FUNCTION system_pending_notifications(int, int);
DROP INDEX IF EXISTS idx_notifications_pending;
UPDATE notifications SET is_read = COALESCE(is_read, FALSE), metadata = COALESCE(metadata, '{}');
ALTER TABLE notifications
    DROP COLUMN status, DROP COLUMN attempts, DROP COLUMN delivery_results, DROP COLUMN delivered_at,
    ALTER COLUMN is_read SET NOT NULL,
    ALTER COLUMN metadata SET NOT NULL,
    -- Where in the user interface the notification leads
    ADD COLUMN link      VARCHAR(500),
    -- While a person has not read a notification, another one with the same key is not created
    ADD COLUMN dedup_key VARCHAR(200);
CREATE UNIQUE INDEX uq_notifications_dedup ON notifications(tenant_id, user_email, dedup_key)
    WHERE NOT is_read AND dedup_key IS NOT NULL;

-- One row per channel outside of the application
CREATE TABLE notification_deliveries (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id       UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    notification_id UUID NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
    channel         VARCHAR(20) NOT NULL,
    status          VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DIGEST', 'DELIVERED', 'FAILED')),
    attempts        INT NOT NULL DEFAULT 0,
    last_error      TEXT,
    delivered_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_notification_deliveries UNIQUE (notification_id, channel)
);
CREATE INDEX idx_notification_deliveries_open ON notification_deliveries(tenant_id, status) WHERE status IN ('DIGEST', 'FAILED');
CALL enable_tenant_rls('notification_deliveries');

DELETE FROM notification_preferences WHERE channel NOT IN ('EMAIL', 'SLACK', 'TEAMS');
UPDATE notification_preferences SET event_types = '[]' WHERE event_types IS NULL OR jsonb_typeof(event_types) <> 'array';
UPDATE notification_preferences SET config = '{}' WHERE config IS NULL OR jsonb_typeof(config) <> 'object';
ALTER TABLE notification_preferences
    ALTER COLUMN channel DROP DEFAULT,
    ALTER COLUMN event_types SET NOT NULL,
    ALTER COLUMN config SET NOT NULL,
    ADD COLUMN digest BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_notification_preferences_channel CHECK (channel IN ('EMAIL', 'SLACK', 'TEAMS'));
ALTER TABLE tenant_users ADD COLUMN language VARCHAR(2) NOT NULL DEFAULT 'en' CHECK (language IN ('en', 'de'));

-- Data quality ------------------------------------------------------------------------------------

UPDATE validation_rules SET rule_type = 'REQUIRED' WHERE rule_type = 'NOT_NULL';
DELETE FROM validation_rules WHERE rule_type NOT IN ('REQUIRED', 'MIN_LENGTH', 'MAX_LENGTH', 'MIN', 'MAX', 'REGEX');
UPDATE validation_rules SET is_active = COALESCE(is_active, TRUE), rule_config = jsonb_build_object('value',
    COALESCE(rule_config ->> 'minLength', rule_config ->> 'maxLength', rule_config ->> 'pattern'));
ALTER TABLE validation_rules
    ALTER COLUMN is_active SET NOT NULL,
    ALTER COLUMN rule_config SET NOT NULL,
    ADD CONSTRAINT ck_validation_rules_type CHECK (rule_type IN ('REQUIRED', 'MIN_LENGTH', 'MAX_LENGTH', 'MIN', 'MAX', 'REGEX'));
ALTER TABLE data_quality_reports
    ADD COLUMN status VARCHAR(10) NOT NULL DEFAULT 'COMPLETED' CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    ADD COLUMN error  TEXT;
CREATE INDEX idx_quality_reports_recent ON data_quality_reports(object_type_id, created_at DESC);

-- Exports and imports -----------------------------------------------------------------------------

ALTER TABLE data_export_jobs RENAME TO data_transfers;
UPDATE data_transfers SET status = 'FAILED', error_message = 'The file is no longer available' WHERE status <> 'FAILED';
ALTER TABLE data_transfers
    DROP COLUMN file_path, DROP COLUMN file_size_bytes, DROP COLUMN object_count, DROP COLUMN export_scope,
    ADD COLUMN kind        VARCHAR(10) NOT NULL DEFAULT 'EXPORT' CHECK (kind IN ('EXPORT', 'IMPORT')),
    ADD COLUMN options     JSONB NOT NULL DEFAULT '{}',
    ADD COLUMN file_id     UUID REFERENCES stored_files(id) ON DELETE SET NULL,
    -- Number of records per kind that are done
    ADD COLUMN progress    JSONB NOT NULL DEFAULT '{}',
    ADD COLUMN created_by  VARCHAR(255),
    ADD CONSTRAINT ck_data_transfers_status CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED'));
CREATE INDEX idx_data_transfers_recent ON data_transfers(tenant_id, created_at DESC);
