package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.Cardinality;
import com.nexoai.ontology.core.domain.UnknownProperties;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Read access to the types of the current tenant, by indexed lookups. */
@Repository
@RequiredArgsConstructor
public class SchemaCatalog {

    private static final String TYPES = """
            SELECT t.id, t.api_name, t.display_name, t.description, t.unknown_properties, t.match_rules, t.lifecycle,
                   COALESCE((SELECT max(v.version) FROM schema_versions v WHERE v.object_type_id = t.id), 1) AS version,
                   COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'name', p.api_name, 'displayName', p.display_name, 'dataType', p.data_type,
                                'primaryKey', COALESCE(p.is_primary_key, FALSE), 'required', COALESCE(p.is_required, FALSE),
                                'defaultValue', p.default_value, 'enumValues', COALESCE(p.enum_values, '[]'),
                                'description', p.description, 'unit', p.unit, 'sensitivity', p.sensitivity, 'formula', p.formula) ORDER BY p.created_at, p.api_name)
                               FROM property_types p WHERE p.object_type_id = t.id), '[]') AS properties
              FROM object_types t WHERE t.is_active
            """;

    private static final String LINKS = """
            SELECT l.id, l.api_name, l.display_name, l.description, l.cardinality, l.properties,
                   s.id AS source_id, s.api_name AS source_name, t.id AS target_id, t.api_name AS target_name
              FROM link_types l
              JOIN object_types s ON s.id = l.source_object_type_id
              JOIN object_types t ON t.id = l.target_object_type_id
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public TypeDefinition type(String name) {
        return findType(name).orElseThrow(() -> OntologyException.notFound("ObjectType", name));
    }

    public Optional<TypeDefinition> findType(String name) {
        return jdbc.query(TYPES + " AND t.api_name = ?", typeMapper(), name).stream().findFirst();
    }

    public TypeDefinition type(UUID id) {
        return jdbc.query(TYPES + " AND t.id = ?", typeMapper(), id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("ObjectType", id));
    }

    public List<TypeDefinition> types() {
        return jdbc.query(TYPES + " ORDER BY t.api_name", typeMapper());
    }

    public LinkDefinition link(String name) {
        return jdbc.query(LINKS + " WHERE l.api_name = ?", linkMapper(), name).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("LinkType", name));
    }

    public List<LinkDefinition> links() {
        return jdbc.query(LINKS + " ORDER BY l.api_name", linkMapper());
    }

    private RowMapper<TypeDefinition> typeMapper() {
        return (rs, i) -> new TypeDefinition(rs.getObject("id", UUID.class), rs.getString("api_name"),
                rs.getString("display_name"), rs.getString("description"),
                UnknownProperties.valueOf(rs.getString("unknown_properties")), rs.getInt("version"),
                mapper.readValue(rs.getString("properties"), new TypeReference<>() {}),
                rs.getString("match_rules") == null ? null : mapper.readValue(rs.getString("match_rules"), MatchRules.class),
                rs.getString("lifecycle") == null ? null : mapper.readValue(rs.getString("lifecycle"), Lifecycle.class));
    }

    private RowMapper<LinkDefinition> linkMapper() {
        return (rs, i) -> new LinkDefinition(rs.getObject("id", UUID.class), rs.getString("api_name"), rs.getString("display_name"),
                rs.getString("description"), rs.getObject("source_id", UUID.class), rs.getString("source_name"),
                rs.getObject("target_id", UUID.class), rs.getString("target_name"), Cardinality.valueOf(rs.getString("cardinality")),
                mapper.readValue(rs.getString("properties"), new TypeReference<>() {}));
    }
}
