-- Groups of patients, defined by criteria. See docs/cohorts.md

CREATE TABLE cohorts (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    name        VARCHAR(200) NOT NULL,
    description VARCHAR(2000),
    definition  JSONB NOT NULL,
    created_by  VARCHAR(255) NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_cohorts UNIQUE (tenant_id, name)
);
CALL enable_tenant_rls('cohorts');

-- Every answer, with all that is needed to get it again
CREATE TABLE cohort_runs (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    cohort_id   UUID REFERENCES cohorts(id) ON DELETE CASCADE,
    definition  JSONB NOT NULL,
    -- The day that ages and periods refer to
    as_of       DATE NOT NULL,
    -- When the data was read
    data_at     TIMESTAMPTZ NOT NULL,
    codes       JSONB NOT NULL,
    patients    INT NOT NULL,
    population  INT NOT NULL,
    -- Hash of the ids of the patients: the same for the same group
    fingerprint CHAR(64) NOT NULL,
    run_by      VARCHAR(255) NOT NULL
);
CREATE INDEX idx_cohort_runs ON cohort_runs(tenant_id, cohort_id, data_at DESC);
CALL enable_tenant_rls('cohort_runs');

-- Counts below this are not shown to those who may not see the patients. 0: all are shown
ALTER TABLE tenants ADD COLUMN min_cohort_size INT NOT NULL DEFAULT 0 CHECK (min_cohort_size BETWEEN 0 AND 100);
