package com.nexoai.ontology.core.connector.oauth;

import com.nexoai.ontology.core.crypto.CryptoService;
import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The services this installation is registered with. The operator maintains them; all workspaces can use them. */
@Service
@RequiredArgsConstructor
public class OAuthProviders implements SecretHolder {

    /** What is known about a service, so that the operator has to enter only the id and the secret of the application. */
    private static final Map<String, OAuthProvider> KNOWN = Map.of("hubspot", new OAuthProvider("hubspot", "HubSpot", null, null,
            "https://app.hubspot.com/oauth/authorize", "https://api.hubapi.com/oauth/v3/token",
            "crm.objects.contacts.read crm.objects.companies.read crm.objects.deals.read tickets",
            List.of("https://api.hubapi.com"), true, Map.of()));

    private final JdbcTemplate jdbc;
    private final CryptoService crypto;
    private final ObjectMapper mapper;

    /** Without the secrets. */
    public List<OAuthProvider> all() {
        return jdbc.query("SELECT * FROM connector_oauth_clients ORDER BY display_name", this::provider).stream().map(p -> p.withSecret(null)).toList();
    }

    /** Creates or changes a registration. Null leaves a value as it is, or takes what is known about the service. */
    @Transactional
    public OAuthProvider save(OAuthProvider entered) {
        OAuthProvider old = find(entered.id()).orElse(null);
        OAuthProvider base = old != null ? old : KNOWN.get(entered.id());
        String tokenUrl = or(entered.tokenUrl(), base == null ? null : base.tokenUrl());
        String secret = entered.clientSecret();
        if (secret == null || secret.isBlank()) {
            if (old == null) throw invalid("clientSecret is required");
            // Otherwise a changed address would receive the stored secret
            if (!old.tokenUrl().equals(tokenUrl)) throw invalid("The address of the token endpoint changed. Enter the secret again.");
            secret = old.clientSecret();
        }
        List<String> origins = entered.apiOrigins() != null ? entered.apiOrigins() : base == null ? List.of() : base.apiOrigins();
        OAuthProvider p = new OAuthProvider(entered.id(), or(or(entered.displayName(), base == null ? null : base.displayName()), entered.id()),
                or(entered.clientId(), base == null ? null : base.clientId()), secret, or(entered.authUrl(), base == null ? null : base.authUrl()), tokenUrl,
                or(entered.scopes(), base == null ? "" : base.scopes()), origins.stream().map(OAuthProviders::origin).distinct().toList(), entered.pkce(),
                entered.authParameters() != null ? entered.authParameters() : base == null ? Map.of() : base.authParameters());
        if (p.clientId() == null) throw invalid("clientId is required");
        address(p.authUrl(), "authUrl");
        address(p.tokenUrl(), "tokenUrl");
        if (p.apiOrigins().isEmpty()) throw invalid("apiOrigins is required: the servers that may receive a token");
        jdbc.update("""
                INSERT INTO connector_oauth_clients (connector_id, display_name, client_id, client_secret_enc, auth_url, token_url, scopes, api_origins, pkce, extra_params)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::text[], ?, ?::jsonb)
                ON CONFLICT (connector_id) DO UPDATE SET display_name = EXCLUDED.display_name, client_id = EXCLUDED.client_id,
                    client_secret_enc = EXCLUDED.client_secret_enc, auth_url = EXCLUDED.auth_url, token_url = EXCLUDED.token_url, scopes = EXCLUDED.scopes,
                    api_origins = EXCLUDED.api_origins, pkce = EXCLUDED.pkce, extra_params = EXCLUDED.extra_params
                """, p.id(), p.displayName(), p.clientId(), crypto.encrypt(p.clientSecret()), p.authUrl(), p.tokenUrl(), p.scopes(),
                p.apiOrigins().toArray(String[]::new), p.pkce(), mapper.writeValueAsString(p.authParameters()));
        return p.withSecret(null);
    }

    /** Fails with a conflict while a workspace has a connection to the service. */
    @Transactional
    public void delete(String id) {
        if (jdbc.update("DELETE FROM connector_oauth_clients WHERE connector_id = ?", id) == 0) throw OntologyException.notFound("Service", id);
    }

    /** With the secret. */
    OAuthProvider get(String id) {
        return find(id).orElseThrow(() -> new OntologyException(ErrorCode.NOT_FOUND, "The operator has not set up a service named " + id));
    }

    private Optional<OAuthProvider> find(String id) {
        return jdbc.query("SELECT * FROM connector_oauth_clients WHERE connector_id = ?", this::provider, id).stream().findFirst();
    }

    private OAuthProvider provider(ResultSet rs, int row) throws SQLException {
        return new OAuthProvider(rs.getString("connector_id"), rs.getString("display_name"), rs.getString("client_id"),
                crypto.decrypt(rs.getString("client_secret_enc")), rs.getString("auth_url"), rs.getString("token_url"), rs.getString("scopes"),
                List.of((String[]) rs.getArray("api_origins").getArray()), rs.getBoolean("pkce"),
                mapper.readValue(rs.getString("extra_params"), new TypeReference<>() {}));
    }

    @Override
    @Transactional
    public int reseal() {
        int changed = 0;
        for (Map.Entry<String, String> row : jdbc.query("SELECT connector_id, client_secret_enc FROM connector_oauth_clients",
                (rs, i) -> Map.entry(rs.getString(1), rs.getString(2)))) {
            if (crypto.usesActiveKey(row.getValue())) continue;
            changed += jdbc.update("UPDATE connector_oauth_clients SET client_secret_enc = ? WHERE connector_id = ? AND client_secret_enc = ?",
                    crypto.encrypt(crypto.decrypt(row.getValue())), row.getKey(), row.getValue());
        }
        return changed;
    }

    /** Scheme, host and port of an address. */
    static String origin(String address) {
        URI uri = address(address, "apiOrigins");
        int port = uri.getPort();
        boolean usual = port == -1 || port == (uri.getScheme().equals("https") ? 443 : 80);
        return uri.getScheme() + "://" + uri.getHost().toLowerCase() + (usual ? "" : ":" + port);
    }

    /** Tokens travel over TLS, except to a server on the same machine. */
    private static URI address(String address, String field) {
        try {
            URI uri = URI.create(address == null ? "" : address);
            if (uri.getHost() != null && uri.getUserInfo() == null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()) && uri.getHost().equals("localhost"))) return uri;
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw invalid(field + " has to be an https address");
    }

    private static String or(String value, String otherwise) {
        return value == null || value.isBlank() ? otherwise : value.trim();
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
