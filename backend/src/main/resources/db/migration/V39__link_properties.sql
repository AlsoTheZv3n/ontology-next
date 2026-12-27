-- V39: properties of links, units and sensitivity of properties, data sources that push several types

ALTER TABLE property_types
    -- What a number counts: CHF, %, kg, or a UCUM code
    ADD COLUMN unit        VARCHAR(50),
    -- IDENTIFYING: names a person. CLINICAL: says something about their health.
    ADD COLUMN sensitivity VARCHAR(20) NOT NULL DEFAULT 'NONE' CHECK (sensitivity IN ('NONE', 'IDENTIFYING', 'CLINICAL'));

ALTER TABLE link_types    ADD COLUMN properties JSONB NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(properties) = 'array');
ALTER TABLE object_links  ADD COLUMN properties JSONB NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(properties) = 'object');
ALTER TABLE pending_links ADD COLUMN properties JSONB NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(properties) = 'object');

-- A system that pushes records names the type of each one
ALTER TABLE data_source_definitions
    ALTER COLUMN object_type_id DROP NOT NULL,
    ADD CONSTRAINT ck_data_source_type CHECK (object_type_id IS NOT NULL OR connector_type = 'PUSH');
