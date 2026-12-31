package com.nexoai.ontology.core.functions;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.expression.ExpressionException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Properties whose value a formula calculates from the other properties of the object. The value is stored with the object, so it
 * can be searched, sorted and exported like any other. {@code ObjectWriter} calls this whenever it writes.
 */
@Service
@RequiredArgsConstructor
public class ComputedProperties {

    /** @param objectTypeId and {@code propertyId} name the property in the API of the schema */
    public record Computed(UUID objectTypeId, String objectType, UUID propertyId, String property, String formula) {}

    private static final Set<String> CLOCK = Set.of("now", "today");

    private final SchemaCatalog schema;
    private final FunctionStore functions;
    private final FunctionLog log;
    private final JobQueue jobs;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;

    /** The formulas of one object type, ready to be used for many objects. */
    public final class Calculator {

        private record Formula(Property property, Expression expression, boolean secret) {}

        private final String type;
        private final List<Formula> formulas;

        private Calculator(TypeDefinition type) {
            this.type = type.name();
            List<Property> computed = type.properties().stream().filter(p -> p.formula() != null).toList();
            Map<String, Expression.Custom> custom = computed.isEmpty() ? Map.of() : functions.custom();
            this.formulas = computed.stream().map(p -> {
                Expression expression = Expression.parse(p.formula(), custom);
                boolean secret = expression.fields().stream().flatMap(f -> type.property(f).stream()).anyMatch(f -> f.sensitivity() != Sensitivity.NONE);
                return new Formula(p, expression, secret);
            }).toList();
        }

        public boolean active() {
            return !formulas.isEmpty();
        }

        /** The properties with their calculated values. A formula that fails gives no value, and does not keep the object from being written. */
        public ObjectNode fill(ObjectNode properties, UUID objectId) {
            if (formulas.isEmpty()) return properties;
            ObjectNode filled = properties.deepCopy();
            formulas.forEach(f -> filled.remove(f.property().name()));
            ObjectNode input = filled.deepCopy();
            for (Formula f : formulas) {
                long start = System.nanoTime();
                String error = null;
                try {
                    JsonNode value = f.expression().evaluate(input);
                    if (!value.isNull()) filled.set(f.property().name(), PropertyValidator.toStored(f.property(), value));
                } catch (ExpressionException | IllegalArgumentException e) {
                    // The message repeats values
                    error = f.secret() ? "The formula does not work for this object. The reason is not shown, because it could contain protected values" : e.getMessage();
                }
                log.property(type + "." + f.property().name(), objectId, System.nanoTime() - start, error);
            }
            return filled;
        }

        /**
         * Takes calculated properties out of what somebody wants to write, if they say what is there already. Adds to
         * {@code refused} the names of others.
         */
        public JsonNode without(JsonNode change, JsonNode current, List<String> refused) {
            if (formulas.isEmpty() || !(change instanceof ObjectNode given)) return change;
            ObjectNode rest = given;
            for (Formula f : formulas) {
                String name = f.property().name();
                JsonNode value = given.get(name);
                if (value == null) continue;
                if (rest == given) rest = given.deepCopy();
                rest.remove(name);
                if (!value.isNull() && (current == null || !value.equals(current.get(name)))) refused.add(name);
            }
            return rest;
        }
    }

    public Calculator of(TypeDefinition type) {
        return new Calculator(type);
    }

    @Transactional(readOnly = true)
    public List<Computed> all() {
        return jdbc.query("SELECT t.id, t.api_name, p.id, p.api_name, p.formula FROM property_types p JOIN object_types t ON t.id = p.object_type_id WHERE p.formula IS NOT NULL AND t.is_active ORDER BY t.api_name, p.api_name",
                (rs, i) -> new Computed(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5)));
    }

    /** Objects that exist are calculated in the background. @param formula null to let the property be written again; the values stay */
    @Transactional
    public void set(UUID typeId, UUID propertyId, String formula) {
        TypeDefinition type = schema.type(typeId);
        String name = jdbc.queryForList("SELECT api_name FROM property_types WHERE id = ? AND object_type_id = ?", String.class, propertyId, typeId).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Property", propertyId));
        Property property = type.requireProperty(name);
        if (formula != null) check(type, property, Expression.parse(formula, functions.custom()));
        jdbc.update("UPDATE property_types SET formula = ? WHERE id = ?", formula, propertyId);
        audit.record("SCHEMA", "FORMULA_CHANGED", "object_type", typeId, formula == null ? Map.of("objectType", type.name(), "property", name) : Map.of("objectType", type.name(), "property", name, "formula", formula));
        if (formula != null) recompute(typeId);
    }

    void recompute(UUID typeId) {
        jobs.enqueueOnce(JobQueue.RECOMPUTE, typeId.toString(), Map.of("objectTypeId", typeId));
    }

    private void check(TypeDefinition type, Property property, Expression formula) {
        if (property.required() || property.primaryKey()) throw invalid(property.name() + " is required, so it cannot depend on a formula that may give no value");
        if (type.lifecycle() != null && type.lifecycle().property().equals(property.name())) throw invalid(property.name() + " holds the state of the objects");
        if (formula.functions().stream().anyMatch(this::readsClock)) throw invalid("The value is stored, so it cannot depend on the current day. Use now() and today() in a workflow");
        Map<Sensitivity, String> read = new LinkedHashMap<>();
        for (String field : formula.fields()) {
            if (field.equals(Expression.WHOLE_DOCUMENT)) throw invalid("Name the properties that the formula reads");
            Property source = type.requireProperty(field);
            if (source.formula() != null || field.equals(property.name())) throw invalid(field + " is calculated itself. A formula reads properties that are entered or delivered");
            if (source.sensitivity() != Sensitivity.NONE) read.putIfAbsent(source.sensitivity(), field);
        }
        // What is calculated from protected values tells something about them
        if (read.size() > 1) throw invalid("A formula cannot read what names a person (" + read.get(Sensitivity.IDENTIFYING) + ") together with what is about health (" + read.get(Sensitivity.CLINICAL) + ")");
        read.forEach((sensitivity, field) -> {
            if (property.sensitivity() != sensitivity) throw invalid(field + " is " + sensitivity + ", so " + property.name() + " has to be as well");
        });
    }

    private boolean readsClock(String function) {
        return CLOCK.contains(function) || functions.find(function).map(f -> Expression.parse(f.expression()).functions().stream().anyMatch(CLOCK::contains)).orElse(false);
    }

    /** After a function changed: the formulas that call it have to be valid still. */
    void functionChanged(String function) {
        Map<String, Expression.Custom> custom = functions.custom();
        List<UUID> concerned = new ArrayList<>();
        for (Computed c : all()) {
            if (!uses(c, function, custom)) continue;
            TypeDefinition type = schema.type(c.objectTypeId());
            check(type, type.requireProperty(c.property()), Expression.parse(c.formula(), custom));
            concerned.add(c.objectTypeId());
        }
        concerned.stream().distinct().forEach(this::recompute);
    }

    /** Computed properties that call a function, as {@code type.property}. */
    List<String> using(String function) {
        Map<String, Expression.Custom> custom = functions.custom();
        return all().stream().filter(c -> uses(c, function, custom)).map(c -> c.objectType() + "." + c.property()).toList();
    }

    private static boolean uses(Computed c, String function, Map<String, Expression.Custom> custom) {
        try {
            return Expression.parse(c.formula(), custom).functions().contains(function);
        } catch (ExpressionException e) {
            throw new ExpressionException("The formula of " + c.objectType() + "." + c.property() + " would no longer work: " + e.getMessage());
        }
    }

    /** Refuses to give up a property that a formula reads. */
    @Transactional(readOnly = true)
    public void requireUnused(UUID typeId, UUID propertyId) {
        TypeDefinition type = schema.type(typeId);
        List<String> names = jdbc.queryForList("SELECT api_name FROM property_types WHERE id = ?", String.class, propertyId);
        Map<String, Expression.Custom> custom = functions.custom();
        type.properties().stream().filter(p -> p.formula() != null && Expression.parse(p.formula(), custom).fields().stream().anyMatch(names::contains)).findFirst().ifPresent(p -> {
            throw new OntologyException(ErrorCode.CONFLICT, "The formula of " + p.name() + " reads this property. Change the formula first");
        });
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
