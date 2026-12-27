package com.nexoai.ontology.core.audit;

import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuditEventService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper mapper;

    /**
     * Writes an event for the current tenant and user, in the caller's transaction: the event is
     * stored exactly when the change it describes is.
     */
    public void record(String category, String eventType, String resourceType, UUID resourceId,
                       Map<String, ?> details) {
        jdbcTemplate.update("""
                INSERT INTO audit_events (category, event_type, actor, resource_type, resource_id, details, ip_address)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                """, category, eventType, TenantContext.getCurrentUser(), resourceType, resourceId,
                mapper.writeValueAsString(details), clientAddress());
    }

    private static String clientAddress() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest().getRemoteAddr() : null;
    }

    public List<Map<String, Object>> query(UUID tenantId, String category,
                                            OffsetDateTime from, OffsetDateTime to, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM audit_events WHERE tenant_id = ?::uuid");
        var params = new java.util.ArrayList<Object>();
        params.add(tenantId.toString());

        if (category != null && !category.isBlank()) {
            sql.append(" AND category = ?");
            params.add(category);
        }
        if (from != null) {
            sql.append(" AND created_at >= ?");
            params.add(java.sql.Timestamp.from(from.toInstant()));
        }
        if (to != null) {
            sql.append(" AND created_at <= ?");
            params.add(java.sql.Timestamp.from(to.toInstant()));
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        params.add(Math.min(limit, 1000));

        return jdbcTemplate.queryForList(sql.toString(), params.toArray());
    }

    public String exportCsv(UUID tenantId, OffsetDateTime from, OffsetDateTime to) {
        List<Map<String, Object>> events = query(tenantId, null, from, to, 10000);

        StringBuilder csv = new StringBuilder();
        csv.append("id,tenant_id,category,event_type,actor,resource_type,resource_id,details,ip_address,created_at\n");

        for (Map<String, Object> event : events) {
            csv.append(csvValue(event.get("id")))
               .append(",").append(csvValue(event.get("tenant_id")))
               .append(",").append(csvValue(event.get("category")))
               .append(",").append(csvValue(event.get("event_type")))
               .append(",").append(csvValue(event.get("actor")))
               .append(",").append(csvValue(event.get("resource_type")))
               .append(",").append(csvValue(event.get("resource_id")))
               .append(",").append(csvValue(event.get("details")))
               .append(",").append(csvValue(event.get("ip_address")))
               .append(",").append(csvValue(event.get("created_at")))
               .append("\n");
        }

        return csv.toString();
    }

    private String csvValue(Object value) {
        if (value == null) return "";
        String str = value.toString();
        if (str.contains(",") || str.contains("\"") || str.contains("\n")) {
            return "\"" + str.replace("\"", "\"\"") + "\"";
        }
        return str;
    }
}
