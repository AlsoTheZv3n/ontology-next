package com.nexoai.ontology.core.action;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class ActionStore {

    private static final String TYPES = """
            SELECT a.*, t.api_name AS target_type FROM action_types a JOIN object_types t ON t.id = a.target_object_type_id
            """;
    private static final String RECORDS = "SELECT l.*, a.api_name AS action_type FROM action_log l JOIN action_types a ON a.id = l.action_type_id ";

    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    Optional<ActionType> type(String name) {
        return jdbc.query(TYPES + " WHERE a.api_name = ?", typeRow(), name).stream().findFirst();
    }

    ActionType type(UUID id) {
        return jdbc.query(TYPES + " WHERE a.id = ?", typeRow(), id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("ActionType", id));
    }

    List<ActionType> types(String targetType) {
        return targetType == null ? jdbc.query(TYPES + " ORDER BY a.api_name", typeRow())
                : jdbc.query(TYPES + " WHERE t.api_name = ? ORDER BY a.api_name", typeRow(), targetType);
    }

    void insertType(ActionType type) {
        jdbc.update("""
                INSERT INTO action_types (id, api_name, display_name, description, target_object_type_id, operation,
                                          requires_approval, allow_self_approval, validation_rules, side_effects)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, type.id(), type.name(), type.displayName(), type.description(), type.targetTypeId(),
                type.operation().name(), type.requiresApproval(), type.allowSelfApproval(),
                mapper.writeValueAsString(type.validationRules()), mapper.writeValueAsString(type.sideEffects()));
    }

    void insert(ActionRecord record) {
        FieldVault.Sealer sealer = sealer("SELECT target_object_type_id FROM action_types WHERE id = ?", record.actionTypeId());
        jdbc.update("""
                INSERT INTO action_log (id, action_type_id, object_id, status, performed_by, params, before_state,
                                        after_state, object_version, session_id, reasoning, error_message)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?)
                """, record.id(), record.actionTypeId(), record.objectId(), record.status().name(), record.performedBy(),
                json(sealer, record.params()), json(sealer, record.beforeState()), json(sealer, record.afterState()), record.objectVersion(),
                record.sessionId(), record.reasoning(), record.errorMessage());
    }

    void finish(UUID id, ActionRecord.Status status, UUID objectId, JsonNode before, JsonNode after, String error) {
        FieldVault.Sealer sealer = sealer("SELECT t.target_object_type_id FROM action_log l JOIN action_types t ON t.id = l.action_type_id WHERE l.id = ?", id);
        jdbc.update("""
                UPDATE action_log SET status = ?, object_id = COALESCE(?, object_id), error_message = ?,
                       before_state = COALESCE(?::jsonb, before_state), after_state = COALESCE(?::jsonb, after_state)
                 WHERE id = ?
                """, status.name(), objectId, error, json(sealer, before), json(sealer, after), id);
    }

    /** Settles a pending action. Only one caller can: the second one finds it settled. */
    boolean decide(UUID id, ActionRecord.Status status, String by, String comment) {
        return jdbc.update("""
                UPDATE action_log SET status = ?, decided_by = ?, decided_at = now(), decision_comment = ?
                 WHERE id = ? AND status = 'PENDING_APPROVAL'
                """, status.name(), by, comment, id) == 1;
    }

    ActionRecord record(UUID id) {
        return jdbc.query(RECORDS + "WHERE l.id = ?", recordRow(), id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Action", id));
    }

    List<ActionRecord> records(UUID objectId, int limit) {
        return jdbc.query(RECORDS + "WHERE (?::uuid IS NULL OR l.object_id = ?::uuid) ORDER BY l.performed_at DESC LIMIT ?",
                recordRow(), objectId, objectId, limit);
    }

    List<ActionRecord> pending(UUID sessionId, int limit) {
        return jdbc.query(RECORDS + """
                WHERE l.status = 'PENDING_APPROVAL' AND (?::uuid IS NULL OR l.session_id = ?::uuid)
                ORDER BY l.performed_at DESC LIMIT ?
                """, recordRow(), sessionId, sessionId, limit);
    }

    private RowMapper<ActionType> typeRow() {
        return (rs, i) -> new ActionType(rs.getObject("id", UUID.class), rs.getString("api_name"),
                rs.getString("display_name"), rs.getString("description"),
                rs.getObject("target_object_type_id", UUID.class), rs.getString("target_type"),
                ActionType.Operation.valueOf(rs.getString("operation")), rs.getBoolean("requires_approval"),
                rs.getBoolean("allow_self_approval"),
                mapper.readValue(rs.getString("validation_rules"), new TypeReference<>() {}),
                mapper.readValue(rs.getString("side_effects"), new TypeReference<>() {}), instant(rs, "created_at"));
    }

    private RowMapper<ActionRecord> recordRow() {
        return (rs, i) -> new ActionRecord(rs.getObject("id", UUID.class), rs.getObject("action_type_id", UUID.class),
                rs.getString("action_type"), rs.getObject("object_id", UUID.class),
                ActionRecord.Status.valueOf(rs.getString("status")), rs.getString("performed_by"), instant(rs, "performed_at"),
                node(rs, "params"), node(rs, "before_state"), node(rs, "after_state"),
                rs.getObject("object_version", Long.class), rs.getObject("session_id", UUID.class), rs.getString("reasoning"),
                rs.getString("decided_by"), instant(rs, "decided_at"), rs.getString("decision_comment"),
                rs.getString("error_message"));
    }

    private JsonNode node(ResultSet rs, String column) throws SQLException {
        return vault.read(rs.getString(column));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private FieldVault.Sealer sealer(String typeOf, UUID id) {
        return vault.sealer(jdbc.queryForObject(typeOf, UUID.class, id));
    }

    private static String json(FieldVault.Sealer sealer, JsonNode node) {
        return node == null ? null : sealer.seal(node).toString();
    }
}
