package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.llm.LlmMessage;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** Sessions, their messages and the audit log of the agent. What was said is encrypted, because it can name people. */
@Repository
@RequiredArgsConstructor
public class AgentStore {

    public record Session(UUID sessionId, Instant createdAt) {}

    public record AuditEntry(UUID sessionId, String performedBy, String userMessage, String agentResponse, JsonNode toolCalls,
                             String model, Integer inputTokens, Integer outputTokens, BigDecimal cost, Instant performedAt) {}

    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    Session create() {
        return jdbc.queryForObject("INSERT INTO agent_sessions (created_by) VALUES (?) RETURNING id, created_at",
                (rs, i) -> new Session(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant()),
                TenantContext.getCurrentUser());
    }

    /** Sessions are private: another user's session does not exist for the caller. */
    void requireOwn(UUID sessionId) {
        Integer own = jdbc.queryForObject("SELECT count(*) FROM agent_sessions WHERE id = ? AND created_by = ?",
                Integer.class, sessionId, TenantContext.getCurrentUser());
        if (own == null || own == 0) throw OntologyException.notFound("Session", sessionId);
    }

    /** What the placeholders in the messages of the session stand for. Null if there are none, or not any more. */
    String placeholders(UUID sessionId) {
        return jdbc.queryForObject("SELECT pseudonyms FROM agent_sessions WHERE id = ?", String.class, sessionId);
    }

    /** Conversations without a message since then forget whom their placeholders stand for. */
    int forgetPlaceholders(Instant before) {
        return jdbc.update("UPDATE agent_sessions SET pseudonyms = NULL WHERE pseudonyms IS NOT NULL AND last_active_at < ?", before.atOffset(ZoneOffset.UTC));
    }

    /**
     * The latest messages, starting with one from the user, as providers demand.
     *
     * @param hidden those with placeholders, or those in clear
     */
    List<LlmMessage> history(UUID sessionId, boolean hidden, int limit) {
        List<LlmMessage> messages = new ArrayList<>(jdbc.query("""
                SELECT role, content, tool_calls, tool_call_id, tool_name FROM agent_messages
                 WHERE session_id = ? AND hidden = ? ORDER BY id DESC LIMIT ?
                """, (rs, i) -> new LlmMessage(LlmMessage.Role.valueOf(rs.getString("role")), vault.openText(rs.getString("content")),
                mapper.treeToValue(vault.openDocument(rs.getString("tool_calls")), new TypeReference<>() {}), rs.getString("tool_call_id"),
                rs.getString("tool_name")), sessionId, hidden, limit));
        Collections.reverse(messages);
        while (!messages.isEmpty() && messages.getFirst().role() != LlmMessage.Role.USER) messages.removeFirst();
        return messages;
    }

    /**
     * Stores a completed turn: its messages, the audit entry and the usage.
     *
     * @param messages     as the model saw them
     * @param placeholders what stands for whom in them, encrypted; null if they are in clear
     * @param question     as the user wrote it; the same for the answer and the calls of tools
     */
    @Transactional
    void saveTurn(UUID sessionId, List<LlmMessage> messages, String placeholders, String question, String answer, Object toolCalls,
                  String model, int inputTokens, int outputTokens, BigDecimal cost) {
        // Placeholders whose meaning was forgotten would now stand for somebody else
        if (placeholders != null) jdbc.update("DELETE FROM agent_messages m USING agent_sessions s WHERE s.id = ? AND s.pseudonyms IS NULL AND m.session_id = s.id AND m.hidden", sessionId);
        jdbc.batchUpdate("""
                INSERT INTO agent_messages (session_id, role, content, tool_calls, tool_call_id, tool_name, hidden)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, ?)
                """, messages.stream().map(m -> new Object[]{sessionId, m.role().name(), vault.sealText(m.content()),
                vault.sealDocument(mapper.valueToTree(m.toolCalls())).toString(), m.toolCallId(), m.toolName(), placeholders != null}).toList());
        jdbc.update("UPDATE agent_sessions SET last_active_at = now(), pseudonyms = ? WHERE id = ?", placeholders, sessionId);
        jdbc.update("""
                INSERT INTO agent_audit_log (session_id, performed_by, user_message, agent_response, tool_calls, model,
                                             input_tokens, output_tokens, cost) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                """, sessionId, TenantContext.getCurrentUser(), vault.sealText(question), vault.sealText(answer), vault.sealDocument(mapper.valueToTree(toolCalls)).toString(),
                model, inputTokens, outputTokens, cost);
        jdbc.update("INSERT INTO usage_events (event_type, resource_id) VALUES ('AGENT_CALL', ?)", sessionId);
    }

    List<AuditEntry> audit(int limit) {
        return jdbc.query("SELECT * FROM agent_audit_log ORDER BY performed_at DESC LIMIT ?", (rs, i) -> new AuditEntry(
                rs.getObject("session_id", UUID.class), rs.getString("performed_by"), vault.openText(rs.getString("user_message")),
                vault.openText(rs.getString("agent_response")), vault.openDocument(rs.getString("tool_calls")), rs.getString("model"),
                rs.getObject("input_tokens", Integer.class), rs.getObject("output_tokens", Integer.class), rs.getBigDecimal("cost"),
                rs.getObject("performed_at", OffsetDateTime.class).toInstant()), limit);
    }
}
