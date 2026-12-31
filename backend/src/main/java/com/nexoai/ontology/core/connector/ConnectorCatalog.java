package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** Kinds of sources a person can choose from, with the fields of the form. */
@Service
@RequiredArgsConstructor
public class ConnectorCatalog {

    /**
     * @param configSchema {@code fields} of the form, {@code preset} for the configuration, and {@code provider} if an account has to be connected
     * @param ready        false if the operator still has to register the platform at the service
     */
    public record Entry(String id, String displayName, String category, String description, String icon, String authType, ConnectorType connectorType,
                        JsonNode configSchema, boolean ready) {}

    private static final String SELECT = """
            SELECT c.*, NOT c.config_schema ? 'provider' OR EXISTS (SELECT 1 FROM connector_oauth_clients p WHERE p.connector_id = c.config_schema ->> 'provider') AS ready
              FROM connector_catalog c WHERE c.is_available
            """.replace("?", "??");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public List<Entry> all() {
        return query(" ORDER BY category, display_name");
    }

    public Entry get(String id) {
        return query(" AND c.id = ?", id).stream().findFirst().orElseThrow(() -> OntologyException.notFound("Connector", id));
    }

    private List<Entry> query(String rest, Object... arguments) {
        return jdbc.query(SELECT + rest, (rs, i) -> new Entry(rs.getString("id"), rs.getString("display_name"), rs.getString("category"),
                rs.getString("description"), rs.getString("icon"), rs.getString("auth_type"), ConnectorType.valueOf(rs.getString("connector_type")),
                mapper.readTree(rs.getString("config_schema")), rs.getBoolean("ready")), arguments);
    }
}
