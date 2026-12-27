package com.nexoai.ontology.core.reporting;

import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Dashboards. What widgets and layout mean is up to the user interface. */
@Service
@RequiredArgsConstructor
public class DashboardService {

    public record Dashboard(UUID id, String name, String description, JsonNode widgets, JsonNode layout, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public List<Dashboard> all() {
        return jdbc.query("SELECT * FROM dashboards ORDER BY name, id", this::dashboard);
    }

    public Dashboard get(UUID id) {
        return jdbc.query("SELECT * FROM dashboards WHERE id = ?", this::dashboard, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Dashboard", id));
    }

    public Dashboard create(String name, String description, JsonNode widgets, JsonNode layout) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO dashboards (id, name, description, widgets, layout) VALUES (?, ?, ?, ?::jsonb, ?::jsonb)",
                id, name, description, text(widgets, "[]"), text(layout, "{}"));
        return get(id);
    }

    public Dashboard update(UUID id, String name, String description, JsonNode widgets, JsonNode layout) {
        jdbc.update("UPDATE dashboards SET name = ?, description = ?, widgets = ?::jsonb, layout = ?::jsonb WHERE id = ?",
                name, description, text(widgets, "[]"), text(layout, "{}"), id);
        return get(id);
    }

    public void delete(UUID id) {
        if (jdbc.update("DELETE FROM dashboards WHERE id = ?", id) == 0) throw OntologyException.notFound("Dashboard", id);
    }

    private static String text(JsonNode node, String otherwise) {
        return node == null || node.isNull() ? otherwise : node.toString();
    }

    private Dashboard dashboard(ResultSet rs, int row) throws SQLException {
        return new Dashboard(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"), mapper.readTree(rs.getString("widgets")),
                mapper.readTree(text(rs.getString("layout"))), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private static String text(String json) {
        return json == null ? "{}" : json;
    }
}
