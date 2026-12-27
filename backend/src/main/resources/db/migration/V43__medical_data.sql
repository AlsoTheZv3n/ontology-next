-- See docs/adr/0005-medical-data.md

ALTER TABLE tenants
    ADD COLUMN medical_data VARCHAR(10) NOT NULL DEFAULT 'BLOCKED' CHECK (medical_data IN ('BLOCKED', 'SYNTHETIC', 'REAL'));

ALTER TABLE data_source_definitions
    -- Someone declared that this source delivers invented data only
    ADD COLUMN synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    DROP CONSTRAINT ck_data_sources_type,
    ADD CONSTRAINT ck_data_sources_type CHECK (connector_type IN ('JDBC', 'REST_API', 'CSV', 'CDC', 'PUSH', 'FHIR')),
    DROP CONSTRAINT ck_data_source_type,
    ADD CONSTRAINT ck_data_source_type CHECK (object_type_id IS NOT NULL OR connector_type IN ('PUSH', 'FHIR'));

INSERT INTO connector_catalog (id, display_name, category, description, icon, auth_type, config_schema, is_available, connector_type) VALUES
('fhir', 'FHIR server', 'MEDICAL', 'Patients, encounters, diagnoses, lab values and prescriptions of a FHIR R4 server', 'heart-pulse', 'API_KEY', '{"fields": [
         {"name": "url", "label": "Base address", "required": true, "placeholder": "https://fhir.example.com/fhir"},
         {"name": "authToken", "label": "Bearer token", "secret": true},
         {"name": "resourceTypes", "label": "Kinds of records", "placeholder": "Patient, Encounter, Condition, Observation"}]}', TRUE, 'FHIR');

ALTER TABLE property_types
    DROP CONSTRAINT ck_property_types_data_type,
    ADD CONSTRAINT ck_property_types_data_type CHECK (data_type IN ('STRING', 'INTEGER', 'FLOAT', 'DECIMAL', 'BOOLEAN', 'DATE', 'DATETIME', 'ENUM',
        'GEO_POINT', 'CODED', 'QUANTITY', 'JSON', 'ARRAY'));
