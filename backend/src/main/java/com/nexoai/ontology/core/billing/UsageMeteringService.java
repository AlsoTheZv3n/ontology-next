package com.nexoai.ontology.core.billing;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Counts what a plan limits per month. */
@Service
@RequiredArgsConstructor
public class UsageMeteringService {

    /** @param events number of events since the beginning of the month, by kind */
    public record Usage(UUID tenantId, Map<String, Long> events) {}

    private final JdbcTemplate jdbc;

    public Usage thisMonth(UUID tenantId) {
        Map<String, Long> events = new TreeMap<>();
        jdbc.query("""
                SELECT event_type, SUM(quantity) FROM usage_events WHERE tenant_id = ? AND created_at >= date_trunc('month', NOW()) GROUP BY event_type
                """, rs -> {
            events.put(rs.getString(1), rs.getLong(2));
        }, tenantId);
        return new Usage(tenantId, events);
    }

    public void record(String eventType, UUID resourceId) {
        jdbc.update("INSERT INTO usage_events (event_type, resource_id) VALUES (?, ?)", eventType, resourceId);
    }

    public void checkLimit(UUID tenantId, String eventType) {
        String column = switch (eventType) {
            case "AGENT_CALL" -> "max_agent_calls_per_month";
            case "SYNC_RUN" -> "max_sync_runs_per_month";
            default -> throw new IllegalArgumentException("No limit for " + eventType);
        };
        Integer allowed = jdbc.queryForObject("SELECT p." + column + " FROM plans p JOIN tenants t ON t.plan = p.id WHERE t.id = ?", Integer.class, tenantId);
        if (allowed == null) return;
        long current = thisMonth(tenantId).events().getOrDefault(eventType, 0L);
        if (current >= allowed) {
            throw new OntologyException(ErrorCode.LIMIT_EXCEEDED, "Usage limit exceeded for " + eventType + ". Current: " + current + ", Max: " + allowed);
        }
    }
}
