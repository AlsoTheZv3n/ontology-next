-- V38: connections to other services through OAuth 2, and templates as files

-- Registered applications, one per service; maintained by the operator --------------------------------

ALTER TABLE connector_oauth_clients
    DROP COLUMN redirect_uri,        -- the same for all, from the public address of the platform
    ADD COLUMN display_name VARCHAR(255),
    -- Servers that may receive a token, such as https://api.hubapi.com
    ADD COLUMN api_origins  TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN pkce         BOOLEAN NOT NULL DEFAULT TRUE;
UPDATE connector_oauth_clients SET display_name = connector_id;
ALTER TABLE connector_oauth_clients ALTER COLUMN display_name SET NOT NULL;

-- Accounts that a workspace connected -----------------------------------------------------------------

CREATE TABLE oauth_connections (
    id            UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id     UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    provider      VARCHAR(100) NOT NULL REFERENCES connector_oauth_clients(connector_id),
    status        VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'NEEDS_AUTHORIZATION')),
    -- Encrypted with the key of the platform
    access_token  TEXT NOT NULL,
    refresh_token TEXT,
    expires_at    TIMESTAMPTZ,
    scope         TEXT,
    created_by    VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_oauth_connections_tenant ON oauth_connections(tenant_id);
CALL enable_tenant_rls('oauth_connections');

-- Consents that were started; a row is used once and lives for minutes
DROP TABLE connector_oauth_states;
CREATE TABLE oauth_states (
    state_hash    VARCHAR(64) PRIMARY KEY,
    tenant_id     UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    provider      VARCHAR(100) NOT NULL REFERENCES connector_oauth_clients(connector_id) ON DELETE CASCADE,
    connection_id UUID REFERENCES oauth_connections(id) ON DELETE CASCADE,
    browser_hash  VARCHAR(64) NOT NULL,
    code_verifier TEXT NOT NULL,
    created_by    VARCHAR(255) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_oauth_states_tenant ON oauth_states(tenant_id, created_at);
CALL enable_tenant_rls('oauth_states');

UPDATE connector_catalog SET is_available = TRUE, connector_type = 'REST_API', auth_type = 'OAUTH2',
       description = 'Contacts, companies, deals and tickets of a HubSpot account',
       config_schema = '{"provider": "hubspot", "fields": [
         {"name": "oauthConnectionId", "label": "Account", "required": true, "connection": true},
         {"name": "url", "label": "Records", "required": true, "options": [
            {"label": "Contacts", "value": "https://api.hubapi.com/crm/v3/objects/contacts"},
            {"label": "Companies", "value": "https://api.hubapi.com/crm/v3/objects/companies"},
            {"label": "Deals", "value": "https://api.hubapi.com/crm/v3/objects/deals"},
            {"label": "Tickets", "value": "https://api.hubapi.com/crm/v3/objects/tickets"}]}],
         "preset": {"dataPath": "$.results", "idField": "id",
                    "pagination": {"type": "CURSOR", "param": "after", "cursorPath": "$.paging.next.after", "sizeParam": "limit", "size": 100}}}'
 WHERE id = 'hubspot';
UPDATE connector_catalog SET config_schema = jsonb_set(config_schema, '{fields}', config_schema -> 'fields'
       || '[{"name": "oauthConnectionId", "label": "Connected account instead of a token", "connection": true}]') WHERE id = 'rest';
ALTER TABLE connector_catalog ALTER COLUMN is_available SET NOT NULL;

-- Templates -------------------------------------------------------------------------------------------

-- They are files of the application now, with a version
DROP TABLE object_type_templates;
CREATE TABLE installed_templates (
    tenant_id    UUID NOT NULL DEFAULT current_tenant_id() REFERENCES tenants(id) ON DELETE CASCADE,
    template_id  VARCHAR(100) NOT NULL,
    version      INT NOT NULL,
    installed_by VARCHAR(255) NOT NULL,
    installed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, template_id)
);
CALL enable_tenant_rls('installed_templates');

CREATE INDEX IF NOT EXISTS idx_audit_events_resource ON audit_events(tenant_id, resource_id) WHERE resource_id IS NOT NULL;
