package com.nexoai.ontology.core.lineage;

import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Where the values of an object came from. ChangeRecorder writes the entries, together with every change. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class LineageService {

    /** Kinds of origin; the column source_type. */
    public enum SourceType { USER, CONNECTOR, ACTION, AGENT, CDC, MIGRATION, SYSTEM }

    /** @param sourceId data source or executed action that made the change */
    public record Entry(UUID id, String property, String oldValue, String newValue, SourceType sourceType, String sourceId, String sourceName,
                        String changedBy, Instant changedAt) {}

    private static final int MAX = 1000;

    private final JdbcTemplate jdbc;

    /** Includes what was said about objects that were merged into this one. @param property null for all properties */
    public List<Entry> of(UUID objectId, String property) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ontology_objects WHERE id = ?)", Boolean.class, objectId))) {
            throw OntologyException.notFound("Object", objectId);
        }
        return jdbc.query("WITH RECURSIVE same(id) AS (SELECT ?::uuid UNION SELECT o.id FROM ontology_objects o JOIN same s ON o.merged_into = s.id)"
                        + " SELECT * FROM property_lineage WHERE object_id IN (SELECT id FROM same) AND (?::text IS NULL OR property_name = ?) ORDER BY changed_at DESC, id LIMIT " + MAX,
                (rs, i) -> new Entry(rs.getObject("id", UUID.class), rs.getString("property_name"), rs.getString("old_value"), rs.getString("new_value"),
                        SourceType.valueOf(rs.getString("source_type")), rs.getString("source_id"), rs.getString("source_name"), rs.getString("changed_by"),
                        rs.getObject("changed_at", OffsetDateTime.class).toInstant()), objectId, property, property);
    }
}
