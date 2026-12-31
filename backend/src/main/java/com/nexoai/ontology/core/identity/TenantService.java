package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** Workspaces and their plan limits. */
@Service
@RequiredArgsConstructor
public class TenantService {

    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");

    public record Tenant(UUID id, String slug, String name, String plan, boolean active,
                         int maxObjectTypes, int maxObjects, int maxConnectors, OffsetDateTime createdAt) {}

    /** What a tenant uses, next to its limits. */
    public record Usage(long objectTypes, long objects, long connectors, long users) {}

    private static final RowMapper<Tenant> TENANT = (rs, i) -> new Tenant(rs.getObject("id", UUID.class),
            rs.getString("api_name"), rs.getString("display_name"), rs.getString("plan"), rs.getBoolean("is_active"),
            rs.getInt("max_object_types"), rs.getInt("max_objects"), rs.getInt("max_connectors"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcTemplate jdbc;

    public Tenant create(String slug, String name, String plan) {
        if (slug == null || !SLUG.matcher(slug).matches()) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED,
                    "The workspace name may contain lower-case letters, digits and hyphens (2 to 63 characters)");
        }
        Map<String, Object> limits = limits(plan);
        try {
            UUID id = jdbc.queryForObject("""
                    INSERT INTO tenants (api_name, display_name, plan, max_object_types, max_objects, max_connectors)
                    VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, slug, name, plan, limits.get("max_object_types"), limits.get("max_objects"),
                    limits.get("max_connectors"));
            return byId(id);
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "The workspace name is taken: " + slug);
        }
    }

    public Tenant byId(UUID id) {
        return jdbc.query("SELECT * FROM tenants WHERE id = ?", TENANT, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Tenant", id));
    }

    public Optional<Tenant> activeBySlug(String slug) {
        return jdbc.query("SELECT * FROM tenants WHERE api_name = ? AND is_active", TENANT, slug).stream().findFirst();
    }

    public List<Tenant> all() {
        return jdbc.query("SELECT * FROM tenants ORDER BY api_name", TENANT);
    }

    public Tenant changePlan(UUID id, String plan) {
        Map<String, Object> limits = limits(plan);
        jdbc.update("""
                UPDATE tenants SET plan = ?, max_object_types = ?, max_objects = ?, max_connectors = ? WHERE id = ?
                """, plan, limits.get("max_object_types"), limits.get("max_objects"), limits.get("max_connectors"), id);
        return byId(id);
    }

    public Tenant setActive(UUID id, boolean active) {
        jdbc.update("UPDATE tenants SET is_active = ? WHERE id = ?", active, id);
        return byId(id);
    }

    public Usage usage(UUID id) {
        return TenantContext.callAs(id, "system:usage", () -> jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM object_types WHERE is_active) AS object_types,
                       (SELECT count(*) FROM ontology_objects WHERE deleted_at IS NULL) AS objects,
                       (SELECT count(*) FROM data_source_definitions) AS connectors,
                       (SELECT count(*) FROM tenant_users WHERE is_active) AS users
                """, (rs, i) -> new Usage(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))));
    }

    private Map<String, Object> limits(String plan) {
        return jdbc.queryForList("SELECT * FROM plans WHERE id = ?", plan).stream().findFirst().orElseThrow(() ->
                new OntologyException(ErrorCode.VALIDATION_FAILED, "Unknown plan: " + plan));
    }
}
