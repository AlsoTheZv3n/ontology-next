package com.nexoai.ontology.core.observation;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The metrics that a tenant has defined. */
@Service
@RequiredArgsConstructor
@Transactional
public class MetricCatalog {

    /** @param objectTypeId null if any type can have it */
    public record Entry(UUID id, UUID objectTypeId, Metric metric) {
        public String name() {
            return metric.apiName();
        }
    }

    private static final String SELECT = """
            SELECT m.*, t.api_name AS object_type FROM metrics m LEFT JOIN object_types t ON t.id = m.object_type_id
            """;

    private final JdbcTemplate jdbc;
    private final SchemaCatalog schema;
    private final AuditEventService audit;

    @Transactional(readOnly = true)
    public List<Entry> all() {
        return jdbc.query(SELECT + " ORDER BY m.api_name", (rs, i) -> {
            String frequency = rs.getString("frequency");
            return new Entry(rs.getObject("id", UUID.class), rs.getObject("object_type_id", UUID.class),
                    new Metric(rs.getString("api_name"), rs.getString("display_name"), rs.getString("description"), rs.getString("unit"), rs.getBoolean("monetary"),
                            frequency == null ? null : Frequency.valueOf(frequency), rs.getString("object_type"), Sensitivity.valueOf(rs.getString("sensitivity"))));
        });
    }

    /** What objects of a type can have. */
    @Transactional(readOnly = true)
    public List<Entry> of(String objectType) {
        UUID type = schema.type(objectType).id();
        return all().stream().filter(m -> m.objectTypeId() == null || m.objectTypeId().equals(type)).toList();
    }

    @Transactional(readOnly = true)
    public Entry get(String name) {
        return all().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow(() -> OntologyException.notFound("Metric", name));
    }

    /** Values over time are numbers that are compared and added up, so they are not encrypted. */
    private static void requireNotIdentifying(Sensitivity sensitivity) {
        if (sensitivity == Sensitivity.IDENTIFYING) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A value over time cannot identify a person. Use a property for that");
    }

    public Entry create(Metric m) {
        requireNotIdentifying(m.sensitivity());
        UUID type = m.objectType() == null ? null : schema.type(m.objectType()).id();
        try {
            jdbc.update("""
                    INSERT INTO metrics (api_name, display_name, description, unit, monetary, frequency, object_type_id, sensitivity)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, m.apiName(), m.displayName(), m.description(), m.unit(), m.monetary(), m.frequency() == null ? null : m.frequency().name(), type,
                    m.sensitivity().name());
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "The metric " + m.apiName() + " exists already");
        }
        Entry created = get(m.apiName());
        audit.record("SCHEMA", "METRIC_CREATED", "metric", created.id(), Map.of("metric", m.apiName()));
        return created;
    }

    /** Name, description and sensitivity can change at any time; what the stored values mean cannot. */
    public Entry update(String name, String displayName, String description, Sensitivity sensitivity) {
        requireNotIdentifying(sensitivity);
        Entry current = get(name);
        jdbc.update("UPDATE metrics SET display_name = COALESCE(?, display_name), description = COALESCE(?, description), sensitivity = COALESCE(?, sensitivity) WHERE id = ?",
                displayName, description, sensitivity == null ? null : sensitivity.name(), current.id());
        audit.record("SCHEMA", "METRIC_CHANGED", "metric", current.id(), Map.of("metric", name));
        return get(name);
    }

    /** @throws OntologyException if there are values, unless they may go too */
    public void delete(String name, boolean withValues) {
        Entry metric = get(name);
        if (!withValues && jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM observations WHERE metric_id = ?)", Boolean.class, metric.id())) {
            throw new OntologyException(ErrorCode.CONFLICT, "The metric " + name + " has values");
        }
        jdbc.update("DELETE FROM metrics WHERE id = ?", metric.id());
        audit.record("SCHEMA", "METRIC_DELETED", "metric", metric.id(), Map.of("metric", name));
    }
}
