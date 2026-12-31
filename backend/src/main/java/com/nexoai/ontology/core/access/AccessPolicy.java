package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.access.DataProfile.Rules;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.TenantKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

/** Finds out which data profile applies to whoever is asking. */
@Component
@RequiredArgsConstructor
public class AccessPolicy {

    /** Prefix of names of API keys in {@link CurrentUser}. */
    private static final String KEY = "apikey:";

    private record Found(UUID profile, String rules, String reason) {}

    /** An assigned profile comes before the one of the workspace, and an emergency access before both. */
    private static final String PROFILE = """
            SELECT p.id, p.rules, (SELECT e.reason FROM emergency_accesses e WHERE e.user_email = who.email AND e.ends_at > now() ORDER BY e.ends_at DESC LIMIT 1) AS reason
              FROM (%s) who JOIN tenants t ON t.id = current_tenant_id() LEFT JOIN data_profiles p ON p.id = COALESCE(who.data_profile_id, t.default_profile_id)
            """;
    private static final RowMapper<Found> FOUND = (rs, i) -> new Found(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3));

    private final JdbcTemplate jdbc;
    private final SchemaCatalog schema;
    private final TenantKeys keys;
    private final ObjectMapper mapper;

    /** Work of the application itself, such as jobs, has no restrictions. */
    public Access current() {
        String actor = TenantContext.getCurrentUser();
        if (actor.startsWith("system:")) return Access.full(null);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof CurrentUser user && user.kind() == CurrentUser.Kind.API_KEY && user.name().equals(actor)) {
            return access(jdbc.query(PROFILE.formatted("SELECT NULL::text AS email, data_profile_id FROM api_keys WHERE id = ?"), FOUND, user.id()));
        }
        return of(actor);
    }

    /** @param actor an e-mail address, or {@code apikey:<name>}, as records of changes name it */
    public Access of(String actor) {
        if (!actor.startsWith(KEY)) return access(jdbc.query(PROFILE.formatted("SELECT email, data_profile_id FROM tenant_users WHERE email = ? AND is_active"), FOUND, actor));
        List<Found> found = jdbc.query(PROFILE.formatted("SELECT DISTINCT NULL::text AS email, data_profile_id FROM api_keys WHERE name = ? AND is_active"), FOUND, actor.substring(KEY.length()));
        if (found.size() > 1) throw new OntologyException(ErrorCode.CONFLICT, "Several API keys have this name, with different data profiles");
        return access(found);
    }

    private Access access(List<Found> found) {
        // Whoever has no account any more sees nothing
        if (found.isEmpty()) return new Access(new Rules(null, null, DataProfile.Level.NONE, null, null, false, false), null, List.of(), List.of(), v -> v);
        Found f = found.getFirst();
        if (f.reason() != null) return Access.full("Emergency: " + f.reason());
        return f.rules() == null ? Access.full(null) : access(f.profile(), mapper.readValue(f.rules(), Rules.class));
    }

    Access access(UUID profile, Rules rules) {
        return new Access(rules, rules.purpose(), schema.types(), schema.links(), value -> keys.pseudonym(profile + "|" + value));
    }
}
