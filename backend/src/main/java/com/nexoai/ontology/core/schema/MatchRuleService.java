package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Reads and changes the {@link MatchRules} of object types. */
@Service
@RequiredArgsConstructor
@Transactional
public class MatchRuleService {

    /** Computes the keys of all objects of a type anew and looks for duplicates. Payload: {@code {"objectTypeId": "…"}}. */
    public static final String APPLY_JOB = "MATCH_RULES";

    private final SchemaCatalog schema;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final JobQueue jobs;
    private final AuditEventService audit;

    /** @param rules null to go back to the common fields */
    public void set(UUID typeId, MatchRules rules) {
        TypeDefinition type = schema.type(typeId);
        if (rules != null) check(type, rules);
        jdbc.update("UPDATE object_types SET match_rules = ?::jsonb, updated_at = now() WHERE id = ?", rules == null ? null : mapper.writeValueAsString(rules), typeId);
        audit.record("CONFIG", "MATCH_RULES_CHANGED", "object_type", typeId, Map.of("objectType", type.name()));
        jobs.enqueueOnce(APPLY_JOB, typeId.toString(), Map.of("objectTypeId", typeId));
    }

    private void check(TypeDefinition type, MatchRules rules) {
        for (MatchRules.Key key : rules.keys()) {
            if (key == null || key.properties() == null || key.properties().isEmpty()) throw invalid("A key needs at least one property");
            for (String name : key.properties()) {
                PropertyDataType dataType = type.requireProperty(name).dataType();
                if (List.of(PropertyDataType.JSON, PropertyDataType.ARRAY, PropertyDataType.GEO_POINT, PropertyDataType.CODED, PropertyDataType.QUANTITY, PropertyDataType.FLOAT).contains(dataType)) {
                    throw invalid(name + " is of type " + dataType + " and cannot identify an object");
                }
            }
        }
        rules.priority().keySet().forEach(type::requireProperty);
        MatchRules.Similarity s = rules.similarity();
        if (s == null) return;
        if (s.property() == null || type.requireProperty(s.property()).dataType() != PropertyDataType.STRING) throw invalid("similarity needs a text property");
        if (s.review() < 0.5 || s.review() > 1) throw invalid("review has to be between 0.5 and 1");
        if (s.merge() != null && (s.merge() < s.review() || s.merge() > 1)) throw invalid("merge has to be between review and 1");
        if (s.within() != null) {
            LinkDefinition link = schema.link(s.within());
            if (!link.sourceTypeId().equals(type.id()) && !link.targetTypeId().equals(type.id())) {
                throw invalid("The link type " + link.name() + " does not belong to " + type.name());
            }
        }
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
