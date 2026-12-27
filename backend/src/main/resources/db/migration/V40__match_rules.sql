-- V40: how objects of a type are recognised as the same, and which source wins

ALTER TABLE object_types
    -- NULL: e-mail, phone, tax number and similar names, for review only
    ADD COLUMN match_rules JSONB CHECK (jsonb_typeof(match_rules) = 'object');
CREATE INDEX idx_ontology_objects_merged ON ontology_objects(merged_into) WHERE merged_into IS NOT NULL;

-- Jobs: tenants take turns, so that a large load of one does not keep the others waiting ------------------

DROP INDEX idx_jobs_due;
CREATE INDEX idx_jobs_due ON jobs(tenant_id, run_at) WHERE status = 'PENDING';
CREATE OR REPLACE FUNCTION system_claim_jobs(max_rows int, lease interval)
    RETURNS TABLE (id uuid, tenant_id uuid, type varchar, payload jsonb, attempts int)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
    WITH busy AS (
        SELECT r.tenant_id, count(*) AS running FROM jobs r WHERE r.status = 'RUNNING' AND r.locked_until >= now() GROUP BY r.tenant_id
    ), chosen AS (
        SELECT d.id FROM (
            SELECT p.id, p.run_at, p.place + COALESCE(b.running, 0) AS turn
              FROM tenants t
              LEFT JOIN busy b ON b.tenant_id = t.id
             CROSS JOIN LATERAL (SELECT w.id, w.run_at, row_number() OVER (ORDER BY w.run_at) AS place FROM (
                    SELECT q.id, q.run_at FROM jobs q WHERE q.tenant_id = t.id AND q.status = 'PENDING' AND q.run_at <= now()
                     ORDER BY q.run_at LIMIT max_rows) w) p
            UNION ALL
            SELECT x.id, x.run_at, 0 FROM jobs x WHERE x.status = 'RUNNING' AND x.locked_until < now()) d
         ORDER BY d.turn, d.run_at LIMIT max_rows
    ), due AS (
        SELECT l.id FROM jobs l JOIN chosen USING (id)
         WHERE (l.status = 'PENDING' AND l.run_at <= now()) OR (l.status = 'RUNNING' AND l.locked_until < now())
           FOR UPDATE OF l SKIP LOCKED
    )
    UPDATE jobs j SET status = 'RUNNING', attempts = j.attempts + 1, locked_until = now() + lease
      FROM due WHERE j.id = due.id
    RETURNING j.id, j.tenant_id, j.type, j.payload, j.attempts
$$;
