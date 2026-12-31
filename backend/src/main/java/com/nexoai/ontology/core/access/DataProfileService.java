package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.access.DataProfile.Rules;
import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Data profiles, who has which, and access in an emergency. */
@Service
@RequiredArgsConstructor
@Transactional
public class DataProfileService {

    /** @param users ids of the users to whom it is assigned; everybody else has the default */
    public record Listed(DataProfile profile, boolean isDefault, List<UUID> users, List<UUID> apiKeys) {}

    /**
     * What applies to the current user.
     *
     * @param profile        null if there are no restrictions
     * @param emergencyUntil null if there is no emergency access at the moment
     */
    public record Mine(String profile, String description, String purpose, Rules rules, boolean emergencyPossible, Instant emergencyUntil) {}

    public record Emergency(UUID id, String user, String reason, Instant startedAt, Instant endsAt) {}

    private static final int MAX_MINUTES = 240;

    private final JdbcTemplate jdbc;
    private final AccessPolicy policy;
    private final AccessLog log;
    private final AuditEventService audit;
    private final NotificationService notifications;
    private final ObjectMapper mapper;

    @Transactional(readOnly = true)
    public List<Listed> all() {
        return jdbc.query("""
                SELECT p.*, p.id IS NOT DISTINCT FROM t.default_profile_id AS is_default, ARRAY(SELECT u.id FROM tenant_users u WHERE u.data_profile_id = p.id) AS users,
                       ARRAY(SELECT k.id FROM api_keys k WHERE k.data_profile_id = p.id AND k.is_active) AS keys
                  FROM data_profiles p JOIN tenants t ON t.id = p.tenant_id ORDER BY p.name
                """, (rs, i) -> new Listed(profile().mapRow(rs, i), rs.getBoolean("is_default"), List.of((UUID[]) rs.getArray("users").getArray()),
                List.of((UUID[]) rs.getArray("keys").getArray())));
    }

    @Transactional(readOnly = true)
    public DataProfile get(UUID id) {
        return jdbc.query("SELECT * FROM data_profiles WHERE id = ?", profile(), id).stream().findFirst().orElseThrow(() -> OntologyException.notFound("Data profile", id));
    }

    private RowMapper<DataProfile> profile() {
        return (rs, i) -> new DataProfile(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"), mapper.readValue(rs.getString("rules"), Rules.class));
    }

    public DataProfile create(String name, String description, Rules rules) {
        UUID id = UUID.randomUUID();
        policy.access(id, rules).validate();
        try {
            jdbc.update("INSERT INTO data_profiles (id, name, description, rules, updated_by) VALUES (?, ?, ?, ?::jsonb, ?)", id, name, description, mapper.writeValueAsString(rules), TenantContext.getCurrentUser());
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "There is a data profile " + name + " already");
        }
        record("DATA_PROFILE_CREATED", id, Map.of("name", name, "rules", rules));
        return get(id);
    }

    /** Takes effect with the next request of everybody who has the profile. */
    public DataProfile update(UUID id, String name, String description, Rules rules) {
        DataProfile before = get(id);
        policy.access(id, rules).validate();
        try {
            jdbc.update("UPDATE data_profiles SET name = ?, description = ?, rules = ?::jsonb, updated_at = now(), updated_by = ? WHERE id = ?",
                    name, description, mapper.writeValueAsString(rules), TenantContext.getCurrentUser(), id);
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "There is a data profile " + name + " already");
        }
        record("DATA_PROFILE_CHANGED", id, Map.of("name", name, "before", before.rules(), "after", rules));
        return get(id);
    }

    public void delete(UUID id) {
        DataProfile profile = get(id);
        try {
            jdbc.update("DELETE FROM data_profiles WHERE id = ?", id);
        } catch (DataIntegrityViolationException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "The data profile is in use. Give those who have it another one first");
        }
        record("DATA_PROFILE_DELETED", id, Map.of("name", profile.name()));
    }

    /** @param profile null for none: whoever has no profile of their own then sees everything that the role permits */
    public void setDefault(UUID profile) {
        if (profile != null) get(profile);
        if (jdbc.update("UPDATE tenants SET default_profile_id = ? WHERE id = ? AND (?::uuid IS NOT NULL OR medical_data <> 'REAL')", profile, TenantContext.getTenantId(), profile) == 0) {
            throw new OntologyException(ErrorCode.CONFLICT, "A workspace with real medical data needs a default data profile");
        }
        record("DEFAULT_DATA_PROFILE_CHANGED", profile, details("profile", profile));
    }

    /** @param profile null for the default of the workspace */
    public void assignToUser(UUID user, UUID profile) {
        if (profile != null) get(profile);
        if (jdbc.update("UPDATE tenant_users SET data_profile_id = ? WHERE id = ?", profile, user) == 0) throw OntologyException.notFound("User", user);
        record("DATA_PROFILE_ASSIGNED", profile, details("user", user));
    }

    public void assignToKey(UUID key, UUID profile) {
        if (profile != null) get(profile);
        if (jdbc.update("UPDATE api_keys SET data_profile_id = ? WHERE id = ?", profile, key) == 0) throw OntologyException.notFound("API key", key);
        record("DATA_PROFILE_ASSIGNED", profile, details("apiKey", key));
    }

    private void record(String event, UUID profile, Map<String, ?> details) {
        audit.record("SECURITY", event, "data_profile", profile, details);
    }

    private static Map<String, Object> details(String name, Object value) {
        Map<String, Object> details = new HashMap<>();
        details.put(name, value);
        return details;
    }

    // Emergency ----------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Mine mine() {
        CurrentUser user = CurrentUser.require();
        String table = user.kind() == CurrentUser.Kind.API_KEY ? "api_keys" : "tenant_users";
        DataProfile profile = jdbc.query("SELECT p.* FROM " + table + " u JOIN tenants t ON t.id = u.tenant_id JOIN data_profiles p ON p.id = COALESCE(u.data_profile_id, t.default_profile_id) WHERE u.id = ?",
                profile(), user.id()).stream().findFirst().orElse(null);
        Instant until = user.kind() != CurrentUser.Kind.USER ? null
                : open("e.user_email = ? AND e.ends_at > now()", user.name()).stream().findFirst().map(Emergency::endsAt).orElse(null);
        return profile == null ? new Mine(null, null, null, null, false, null)
                : new Mine(profile.name(), profile.description(), profile.rules().purpose(), profile.rules(), profile.rules().emergency() && user.kind() == CurrentUser.Kind.USER, until);
    }

    /** Lifts the restrictions of the current user for some time. Owners learn about it at once. */
    public Emergency begin(String reason, Integer minutes) {
        CurrentUser user = CurrentUser.requirePerson();
        if (!mine().emergencyPossible()) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not provide for emergency access");
        int duration = minutes == null ? 60 : minutes;
        if (duration < 1 || duration > MAX_MINUTES) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Emergency access lasts between 1 and " + MAX_MINUTES + " minutes");
        String text = reason == null ? "" : reason.trim();
        if (text.length() < 10) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Say in a few words why this is an emergency");
        UUID id = jdbc.queryForObject("INSERT INTO emergency_accesses (user_email, reason, ends_at) VALUES (?, ?, now() + ? * interval '1 minute') RETURNING id", UUID.class, user.name(), text, duration);
        log.append("Emergency: " + text, "emergency access", List.of(), List.of(), List.of(), 0, duration + " minutes");
        audit.record("SECURITY", "EMERGENCY_ACCESS_STARTED", "emergency_access", id, Map.of("reason", text, "minutes", duration));
        notifications.notifyHolders(Permission.PRIVACY_MANAGE, null, EventType.EMERGENCY_ACCESS, Map.of("user", user.name(), "reason", text, "minutes", duration), "/access-log?actor=" + user.name(), null);
        return open("e.id = ?", id).getFirst();
    }

    /** The person no longer needs it. */
    public void end() {
        CurrentUser user = CurrentUser.requirePerson();
        int ended = jdbc.update("UPDATE emergency_accesses SET ends_at = now() WHERE user_email = ? AND ends_at > now()", user.name());
        if (ended > 0) audit.record("SECURITY", "EMERGENCY_ACCESS_ENDED", "user", user.id(), Map.of());
    }

    @Transactional(readOnly = true)
    public List<Emergency> emergencies(int limit) {
        return open("TRUE").stream().limit(Math.clamp(limit, 1, 500)).toList();
    }

    private List<Emergency> open(String condition, Object... arguments) {
        return jdbc.query("SELECT * FROM emergency_accesses e WHERE " + condition + " ORDER BY e.ends_at DESC LIMIT 500", (rs, i) -> new Emergency(rs.getObject("id", UUID.class), rs.getString("user_email"),
                rs.getString("reason"), rs.getObject("started_at", OffsetDateTime.class).toInstant(), rs.getObject("ends_at", OffsetDateTime.class).toInstant()), arguments);
    }
}
