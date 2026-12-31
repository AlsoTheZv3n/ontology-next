package com.nexoai.ontology.core.apikey;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.TenantBoundSecret;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * API keys: opaque, hashed at rest, limited to explicit scopes. A scope is the value of a
 * {@link Permission}; a key never gets more than its creator has, and shows the same data.
 */
@Service
@RequiredArgsConstructor
public class ApiKeyService {

    public static final String PREFIX = "nxo_";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AuditEventService audit;

    /** A key that was accepted for the current request. */
    public record AcceptedKey(UUID id, UUID tenantId, String name, List<String> scopes) {}

    public record ApiKey(UUID id, String name, String hint, List<String> scopes, boolean active, String createdBy,
                         OffsetDateTime createdAt, OffsetDateTime expiresAt, OffsetDateTime lastUsedAt) {}

    /** The only moment at which the key itself is known. */
    public record CreatedKey(ApiKey key, String secret) {}

    @Transactional
    public CreatedKey create(String name, List<String> scopes, OffsetDateTime expiresAt) {
        List<String> granted = validateScopes(scopes);
        if (expiresAt != null && !expiresAt.isAfter(OffsetDateTime.now())) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The expiry has to be in the future");
        }
        TenantBoundSecret secret = TenantBoundSecret.create(PREFIX, TenantContext.getTenantId());
        UUID id = jdbc.queryForObject("""
                INSERT INTO api_keys (key_prefix, key_hash, name, scopes, expires_at, created_by, data_profile_id)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, (SELECT data_profile_id FROM tenant_users WHERE email = ?)) RETURNING id
                """, UUID.class, secret.hint(), secret.hash(), name, mapper.writeValueAsString(granted),
                expiresAt, TenantContext.getCurrentUser(), TenantContext.getCurrentUser());
        audit.record("SECURITY", "API_KEY_CREATED", "api_key", id, java.util.Map.of("name", name, "scopes", granted));
        return new CreatedKey(find(id), secret.value());
    }

    private static List<String> validateScopes(List<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "An API key needs at least one scope");
        }
        for (String scope : scopes) {
            Permission permission = Permission.of(scope).orElseThrow(() ->
                    new OntologyException(ErrorCode.VALIDATION_FAILED, "Unknown scope: " + scope));
            if (!CurrentUser.has(permission)) {
                throw new OntologyException(ErrorCode.FORBIDDEN, "You cannot grant a scope you do not have: " + scope);
            }
        }
        return List.copyOf(new TreeSet<>(scopes));
    }

    /** Verifies a presented key inside the tenant it names. */
    public Optional<AcceptedKey> authenticate(String raw) {
        return TenantBoundSecret.parse(PREFIX, raw).flatMap(secret ->
                TenantContext.callAs(secret.tenantId(), "system:api-key", () -> lookUp(secret)));
    }

    private Optional<AcceptedKey> lookUp(TenantBoundSecret secret) {
        List<AcceptedKey> found = jdbc.query("""
                SELECT k.id, k.name, k.scopes FROM api_keys k JOIN tenants t ON t.id = k.tenant_id
                 WHERE k.key_hash = ? AND k.is_active AND t.is_active
                   AND (k.expires_at IS NULL OR k.expires_at > now())
                """, (rs, i) -> new AcceptedKey(rs.getObject("id", UUID.class), secret.tenantId(),
                rs.getString("name"), scopes(rs.getString("scopes"))), secret.hash());
        // One write per minute at most, however busy the key is
        found.forEach(key -> jdbc.update("""
                UPDATE api_keys SET last_used_at = now()
                 WHERE id = ? AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute')
                """, key.id()));
        return found.stream().findFirst();
    }

    public List<ApiKey> list() {
        return jdbc.query("SELECT * FROM api_keys ORDER BY created_at DESC", rowMapper());
    }

    private ApiKey find(UUID id) {
        return jdbc.query("SELECT * FROM api_keys WHERE id = ?", rowMapper(), id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("API key", id));
    }

    @Transactional
    public void revoke(UUID id) {
        if (jdbc.update("UPDATE api_keys SET is_active = FALSE WHERE id = ?", id) == 0) {
            throw OntologyException.notFound("API key", id);
        }
        audit.record("SECURITY", "API_KEY_REVOKED", "api_key", id, java.util.Map.of());
    }

    private RowMapper<ApiKey> rowMapper() {
        return (rs, i) -> new ApiKey(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getString("key_prefix"), scopes(rs.getString("scopes")), rs.getBoolean("is_active"),
                rs.getString("created_by"), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class), rs.getObject("last_used_at", OffsetDateTime.class));
    }

    private List<String> scopes(String json) {
        return mapper.readValue(json, new TypeReference<List<String>>() {});
    }
}
