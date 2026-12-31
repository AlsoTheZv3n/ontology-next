-- Who may see which data, see docs/adr/0007-data-profiles.md

CREATE TABLE data_profiles (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    name        VARCHAR(100) NOT NULL,
    description VARCHAR(2000),
    rules       JSONB NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by  VARCHAR(255),
    CONSTRAINT uq_data_profiles UNIQUE (tenant_id, name)
);
CALL enable_tenant_rls('data_profiles');

-- NULL: the default profile of the workspace
ALTER TABLE tenant_users ADD COLUMN data_profile_id UUID REFERENCES data_profiles(id);
ALTER TABLE api_keys ADD COLUMN data_profile_id UUID REFERENCES data_profiles(id);
-- NULL: whoever has no profile sees everything that the role permits
ALTER TABLE tenants ADD COLUMN default_profile_id UUID REFERENCES data_profiles(id);

CREATE TABLE emergency_accesses (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    user_email VARCHAR(255) NOT NULL,
    reason     VARCHAR(500) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ends_at    TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_emergency_accesses_open ON emergency_accesses(tenant_id, user_email, ends_at);
CALL enable_tenant_rls('emergency_accesses');

-- What the data was needed for: the purpose of the profile, or the reason of an emergency access
ALTER TABLE access_log ADD COLUMN purpose VARCHAR(600);
