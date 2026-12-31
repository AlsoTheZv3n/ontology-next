-- V34: users, sessions, invitations and platform administrators.

-- V6 created an owner login in every installation. Logins are created by registration,
-- invitation or the dev profile, never by a migration.
DELETE FROM tenant_users
 WHERE id = '00000000-0000-0000-0000-000000000002'
   AND password_hash = '$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy';

UPDATE tenant_users SET email = lower(trim(email));
UPDATE tenant_users SET role = 'MEMBER' WHERE role NOT IN ('OWNER', 'ADMIN', 'MEMBER', 'VIEWER');
ALTER TABLE tenant_users
    ADD COLUMN is_active     BOOLEAN     NOT NULL DEFAULT TRUE,
    ADD COLUMN last_login_at TIMESTAMPTZ,
    ADD COLUMN updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD CONSTRAINT ck_tenant_users_role CHECK (role IN ('OWNER', 'ADMIN', 'MEMBER', 'VIEWER')),
    ADD CONSTRAINT ck_tenant_users_email CHECK (email = lower(email));

ALTER TABLE tenants
    ADD CONSTRAINT ck_tenants_api_name CHECK (api_name ~ '^[a-z0-9][a-z0-9-]{1,62}$') NOT VALID;

-- Rotating refresh tokens. A family is one login; using a token twice revokes the family.
CREATE TABLE refresh_tokens (
    id          UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    user_id     UUID NOT NULL REFERENCES tenant_users(id) ON DELETE CASCADE,
    family_id   UUID NOT NULL,
    token_hash  CHAR(64) NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ
);
CREATE INDEX idx_refresh_tokens_family ON refresh_tokens(family_id);
CREATE INDEX idx_refresh_tokens_user ON refresh_tokens(user_id);
CALL enable_tenant_rls('refresh_tokens');

-- One-time tokens for invitations and password resets.
CREATE TABLE user_tokens (
    id          UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id   UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    purpose     VARCHAR(20) NOT NULL CHECK (purpose IN ('INVITATION', 'PASSWORD_RESET')),
    email       VARCHAR(255) NOT NULL,
    role        VARCHAR(50) CHECK (role IN ('OWNER', 'ADMIN', 'MEMBER', 'VIEWER')),
    token_hash  CHAR(64) NOT NULL UNIQUE,
    created_by  VARCHAR(255) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    CHECK (purpose <> 'INVITATION' OR role IS NOT NULL)
);
CALL enable_tenant_rls('user_tokens');

-- Operators of the installation. They belong to no tenant and cannot see tenant data.
CREATE TABLE platform_users (
    id            UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    email         VARCHAR(255) NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash VARCHAR(255) NOT NULL,
    is_active     BOOLEAN NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- API keys carry their tenant and expire as timestamps; key_prefix shows the secret's first characters.
ALTER TABLE api_keys
    ALTER COLUMN key_prefix TYPE VARCHAR(16),
    ALTER COLUMN scopes SET DEFAULT '[]',
    ALTER COLUMN scopes SET NOT NULL,
    ADD COLUMN created_by VARCHAR(255);
UPDATE api_keys SET is_active = FALSE;   -- the key format changes, old keys cannot be verified
CREATE UNIQUE INDEX uq_api_keys_hash ON api_keys(key_hash);
