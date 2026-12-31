package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Defines the lifecycles of object types. {@link com.nexoai.ontology.core.object.ObjectWriter} holds changes to them. */
@Service
@RequiredArgsConstructor
@Transactional
public class LifecycleService {

    private final SchemaCatalog schema;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AuditEventService audit;

    /** @param lifecycle null to let every change through again */
    public void set(UUID typeId, Lifecycle lifecycle) {
        TypeDefinition type = schema.type(typeId);
        if (lifecycle != null) check(type, lifecycle);
        jdbc.update("UPDATE object_types SET lifecycle = ?::jsonb, updated_at = now() WHERE id = ?", lifecycle == null ? null : mapper.writeValueAsString(lifecycle), typeId);
        audit.record("CONFIG", "LIFECYCLE_CHANGED", "object_type", typeId, Map.of("objectType", type.name()));
    }

    /** Refuses to give up a property that holds the state of objects. */
    @Transactional(readOnly = true)
    public void requireUnused(UUID typeId, UUID propertyId) {
        Lifecycle lifecycle = schema.type(typeId).lifecycle();
        if (lifecycle == null) return;
        List<String> names = jdbc.queryForList("SELECT api_name FROM property_types WHERE id = ?", String.class, propertyId);
        if (names.contains(lifecycle.property())) {
            throw new OntologyException(ErrorCode.CONFLICT, lifecycle.property() + " holds the state of the objects. Remove the lifecycle first");
        }
    }

    private void check(TypeDefinition type, Lifecycle l) {
        if (l.property() == null) throw invalid("property is missing");
        Property property = type.requireProperty(l.property());
        if (property.dataType() != PropertyDataType.ENUM) throw invalid(property.name() + " has to be of type ENUM");
        requireState(property, l.initial());
        if (l.transitions().isEmpty()) throw invalid("A lifecycle needs at least one transition");
        Set<String> seen = new HashSet<>();
        for (Lifecycle.Transition t : l.transitions()) {
            requireState(property, t.from());
            requireState(property, t.to());
            if (t.from().equals(t.to())) throw invalid("The transition from " + t.from() + " leads nowhere");
            if (!seen.add(t.from() + "\n" + t.to())) throw invalid("The transition from " + t.from() + " to " + t.to() + " is there twice");
            if (t.action() == null) continue;
            Boolean fits = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM action_types WHERE api_name = ? AND target_object_type_id = ? AND operation = 'UPDATE')",
                    Boolean.class, t.action(), type.id());
            if (!Boolean.TRUE.equals(fits)) throw invalid("There is no action " + t.action() + " that changes a " + type.name());
        }
    }

    private static void requireState(Property property, String state) {
        if (!property.enumValues().contains(state)) throw invalid(state + " is not one of the values of " + property.name());
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
