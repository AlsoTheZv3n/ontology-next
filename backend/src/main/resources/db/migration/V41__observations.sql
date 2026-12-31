-- Values over time, see docs/adr/0004-observations.md

CREATE TABLE metrics (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id       UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    api_name        VARCHAR(100) NOT NULL,
    display_name    VARCHAR(255) NOT NULL,
    description     TEXT,
    unit            VARCHAR(50),
    -- Values are amounts of money and name their currency
    monetary        BOOLEAN NOT NULL DEFAULT FALSE,
    -- Applies to values without a beginning; the others show it by their length
    frequency       VARCHAR(10),
    object_type_id  UUID REFERENCES object_types(id) ON DELETE CASCADE,
    sensitivity     VARCHAR(20) NOT NULL DEFAULT 'NONE',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_metrics UNIQUE (tenant_id, api_name)
);
CALL enable_tenant_rls('metrics');

CREATE TABLE observations (
    id                UUID NOT NULL DEFAULT gen_random_uuid(),
    tenant_id         UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    object_id         UUID NOT NULL REFERENCES ontology_objects(id) ON DELETE CASCADE,
    -- The object that the value was written for. Differs from object_id after a merge, so that it can be undone.
    origin_object_id  UUID NOT NULL,
    metric_id         UUID NOT NULL REFERENCES metrics(id) ON DELETE CASCADE,
    data_source_id    UUID REFERENCES data_source_definitions(id),
    -- NULL for a value at a moment, such as a closing price
    starts_at         TIMESTAMPTZ,
    ends_at           TIMESTAMPTZ NOT NULL,
    frequency         VARCHAR(10),
    value             NUMERIC NOT NULL,
    unit              VARCHAR(50),
    currency          CHAR(3),
    reference         VARCHAR(1000),
    -- When the value became known: the day of publication, or when it was stored
    known_from        TIMESTAMPTZ NOT NULL,
    superseded_at     TIMESTAMPTZ,
    fetched_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (object_id, metric_id, ends_at, id)
) PARTITION BY HASH (object_id);

DO $$
BEGIN
    FOR i IN 0..15 LOOP
        EXECUTE format('CREATE TABLE %I PARTITION OF observations FOR VALUES WITH (MODULUS 16, REMAINDER %s)', 'observations_p' || i, i);
        EXECUTE format('CALL enable_tenant_rls(%L)', 'observations_p' || i);
    END LOOP;
END $$;
CALL enable_tenant_rls('observations');

-- One current value per object, metric, period and source
CREATE UNIQUE INDEX uq_observations_current
    ON observations (object_id, metric_id, ends_at, starts_at, data_source_id, origin_object_id) NULLS NOT DISTINCT
 WHERE superseded_at IS NULL;
