-- Formulas under a name, computed properties and a record of what they did. See docs/functions.md

CREATE TABLE functions (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    name        VARCHAR(50) NOT NULL,
    description VARCHAR(2000),
    parameters  TEXT[] NOT NULL,
    expression  TEXT NOT NULL,
    updated_by  VARCHAR(255) NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_functions UNIQUE (tenant_id, name)
);
CALL enable_tenant_rls('functions');

-- NULL: the value is entered or delivered
ALTER TABLE property_types ADD COLUMN formula TEXT;

CREATE TABLE function_executions (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    -- Name of a function, or type and property as in Patient.bmi
    formula     VARCHAR(300) NOT NULL,
    used_in     VARCHAR(10) NOT NULL CHECK (used_in IN ('PROPERTY', 'WORKFLOW', 'TEST')),
    outcome     VARCHAR(10) NOT NULL CHECK (outcome IN ('OK', 'FAILED')),
    -- Executions with the same outcome in one transaction, such as those of a batch, are one row
    executions  INT NOT NULL,
    total_us    BIGINT NOT NULL,
    max_us      BIGINT NOT NULL,
    -- One of the objects, and what went wrong with it
    object_id   UUID,
    run_id      UUID,
    error       VARCHAR(1000),
    executed_by VARCHAR(255) NOT NULL,
    executed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_function_executions ON function_executions(tenant_id, formula, id DESC);
CREATE INDEX idx_function_executions_age ON function_executions(tenant_id, executed_at);
CALL enable_tenant_rls('function_executions');
