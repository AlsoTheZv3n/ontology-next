package com.nexoai.ontology.core.audit;

import com.nexoai.ontology.core.tenant.TenantContext;
import com.opencsv.CSVWriterBuilder;
import com.opencsv.ICSVWriter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.Writer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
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

    /** Every condition can be null. */
    public record Filter(String category, String actor, UUID resourceId, OffsetDateTime from, OffsetDateTime to) {}

    @Transactional(readOnly = true)
    public List<AuditEvent> query(Filter filter, int limit) {
        List<Object> arguments = new ArrayList<>();
        String sql = select(filter, arguments) + " LIMIT ?";
        arguments.add(Math.clamp(limit, 1, 1000));
        return jdbcTemplate.query(sql, this::event, arguments.toArray());
    }

    /** Writes the events row by row, however many there are. */
    @Transactional(readOnly = true)
    public void exportCsv(Filter filter, Writer out) {
        List<Object> arguments = new ArrayList<>();
        String sql = select(filter, arguments);
        JdbcTemplate portions = new JdbcTemplate(jdbcTemplate.getDataSource());
        portions.setFetchSize(500);   // inside a transaction, the driver then reads in portions
        ICSVWriter csv = new CSVWriterBuilder(out).build();
        csv.writeNext(new String[]{"id", "createdAt", "category", "type", "actor", "resourceType", "resourceId", "details", "ipAddress"}, false);
        portions.query(sql, rs -> {
            AuditEvent e = event(rs, 0);
            csv.writeNext(new String[]{e.id().toString(), e.createdAt().toString(), cell(e.category()), cell(e.type()), cell(e.actor()), cell(e.resourceType()),
                    e.resourceId() == null ? "" : e.resourceId().toString(), cell(e.details().toString()), cell(e.ipAddress())}, false);
        }, arguments.toArray());
        csv.flushQuietly();
    }

    /** Spreadsheets execute a cell that starts like a formula. */
    static String cell(String text) {
        if (text == null) return "";
        return !text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0 ? "'" + text : text;
    }

    private static String select(Filter filter, List<Object> arguments) {
        StringBuilder sql = new StringBuilder("SELECT * FROM audit_events WHERE TRUE");
        condition(sql, arguments, " AND category = ?", filter.category());
        condition(sql, arguments, " AND actor = ?", filter.actor());
        condition(sql, arguments, " AND resource_id = ?", filter.resourceId());
        condition(sql, arguments, " AND created_at >= ?", filter.from());
        condition(sql, arguments, " AND created_at < ?", filter.to());
        return sql.append(" ORDER BY created_at DESC, id").toString();
    }

    private static void condition(StringBuilder sql, List<Object> arguments, String condition, Object value) {
        if (value == null || value.equals("")) return;
        sql.append(condition);
        arguments.add(value);
    }

    private AuditEvent event(ResultSet rs, int row) throws SQLException {
        String details = rs.getString("details");
        return new AuditEvent(rs.getObject("id", UUID.class), rs.getString("category"), rs.getString("event_type"), rs.getString("actor"),
                rs.getString("resource_type"), rs.getObject("resource_id", UUID.class), mapper.readTree(details == null ? "{}" : details),
                rs.getString("ip_address"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
