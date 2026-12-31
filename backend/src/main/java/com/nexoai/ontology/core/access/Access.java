package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.access.DataProfile.Level;
import com.nexoai.ontology.core.access.DataProfile.RowRule;
import com.nexoai.ontology.core.access.DataProfile.Rules;
import com.nexoai.ontology.core.access.DataProfile.TypeRule;
import com.nexoai.ontology.core.access.DataProfile.Visibility;
import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.PropertySql;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * What the current user may see and change: a data profile, applied to the schema of the workspace. {@link AccessPolicy} knows
 * whose it is.
 */
public final class Access {

    /** No restrictions besides those of the role. */
    static Access full(String purpose) {
        return new Access(null, purpose, List.of(), List.of(), UnaryOperator.identity());
    }

    private final Rules rules;
    private final String purpose;
    private final Map<UUID, TypeDefinition> types;
    private final Map<String, LinkDefinition> links;
    private final UnaryOperator<String> pseudonym;

    /** @param rules null for no restrictions */
    Access(Rules rules, String purpose, List<TypeDefinition> types, List<LinkDefinition> links, UnaryOperator<String> pseudonym) {
        this.rules = rules;
        this.purpose = purpose;
        this.types = types.stream().collect(Collectors.toMap(TypeDefinition::id, Function.identity()));
        this.links = links.stream().collect(Collectors.toMap(LinkDefinition::name, Function.identity()));
        this.pseudonym = pseudonym;
    }

    public boolean full() {
        return rules == null;
    }

    /** For the access log; null if there is none. */
    public String purpose() {
        return purpose;
    }

    public boolean mayExport() {
        return rules == null || rules.export();
    }

    // Types and properties -------------------------------------------------------------------------------

    private TypeRule rule(TypeDefinition type) {
        return rules.types().get(type.name());
    }

    private Level level(TypeDefinition type) {
        if (rules == null) return Level.WRITE;
        TypeRule rule = rule(type);
        return rule == null || rule.level() == null ? rules.otherTypes() : rule.level();
    }

    public boolean sees(UUID typeId) {
        return rules == null || types.containsKey(typeId) && level(types.get(typeId)).includes(Level.READ);
    }

    private Visibility visibility(TypeDefinition type, Sensitivity sensitivity) {
        if (rules == null) return Visibility.VISIBLE;
        TypeRule rule = rule(type);
        return switch (sensitivity) {
            case NONE -> Visibility.VISIBLE;
            case IDENTIFYING -> rule == null || rule.identifying() == null ? rules.identifying() : rule.identifying();
            case CLINICAL -> rule == null || rule.clinical() == null ? rules.clinical() : rule.clinical();
        };
    }

    /** Whether everything of the class in objects of this type is visible as it is. */
    public boolean sees(UUID typeId, Sensitivity sensitivity) {
        return rules == null || sees(typeId) && visibility(types.get(typeId), sensitivity) == Visibility.VISIBLE;
    }

    public boolean seesEverything(UUID typeId) {
        return sees(typeId, Sensitivity.IDENTIFYING) && sees(typeId, Sensitivity.CLINICAL) && (rules == null || rowRule(types.get(typeId)) == null);
    }

    /** A type that somebody may not see does not exist for them. */
    public void requireType(TypeDefinition type) {
        if (!level(type).includes(Level.READ)) throw OntologyException.notFound("ObjectType", type.name());
    }

    /** For everything that would tell something about the values of a property, such as a filter. */
    public void requireVisible(TypeDefinition type, String property) {
        if (rules == null || property == null) return;
        Property p = type.requireProperty(property);
        if (visibility(type, p.sensitivity()) != Visibility.VISIBLE) throw hidden(property);
    }

    public void requireVisible(TypeDefinition type, Collection<Filter> filters) {
        if (rules != null && filters != null) filters.forEach(f -> requireVisible(type, f.property()));
    }

    public void requireClass(TypeDefinition type, Sensitivity sensitivity, String what) {
        if (visibility(type, sensitivity) != Visibility.VISIBLE) throw hidden(what);
    }

    private static OntologyException hidden(String what) {
        return new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not show " + what);
    }

    /** @param properties that are to be written */
    public void requireWrite(TypeDefinition type, Collection<String> properties) {
        if (rules == null) return;
        requireType(type);
        if (!level(type).includes(Level.WRITE)) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not allow to change objects of the type " + type.name());
        for (String property : properties) {
            if (type.property(property).isPresent()) requireVisible(type, property);
        }
    }

    // Values -------------------------------------------------------------------------------------------

    public OntologyObject show(OntologyObject object) {
        if (rules == null) {
            AccessChannel.seen(object.getObjectTypeId(), object.getProperties());
            return object;
        }
        JsonNode shown = show(object.getObjectTypeId(), object.getProperties());
        return object.toBuilder().properties(shown).masked(masked(object.getObjectTypeId(), object.getProperties(), shown)).build();
    }

    private Set<String> masked(UUID typeId, JsonNode before, JsonNode after) {
        Set<String> names = new LinkedHashSet<>(before.propertyNames());
        names.removeIf(name -> before.get(name).equals(after.get(name)));
        return names;
    }

    /** The properties without those that are hidden, and with pseudonyms in place of values that recognise somebody. */
    public JsonNode show(UUID typeId, JsonNode properties) {
        JsonNode shown = visible(typeId, properties);
        if (shown != null) AccessChannel.seen(typeId, shown);
        return shown;
    }

    private JsonNode visible(UUID typeId, JsonNode properties) {
        if (rules == null || !(properties instanceof ObjectNode given)) return properties;
        TypeDefinition type = types.get(typeId);
        ObjectNode shown = given.objectNode();
        if (type == null) return shown;
        given.properties().forEach(e -> {
            Property p = type.property(e.getKey()).orElse(null);
            // What the schema does not know can be anything
            Visibility v = p != null ? visibility(type, p.sensitivity()) : seesEverything(typeId) ? Visibility.VISIBLE : Visibility.HIDDEN;
            if (v == Visibility.VISIBLE) shown.set(e.getKey(), e.getValue());
            else if (v == Visibility.PSEUDONYM && recognises(type, p) && e.getValue().isString()) shown.put(e.getKey(), pseudonym.apply(e.getValue().stringValue()));
        });
        return shown;
    }

    /** Whether a property alone tells who somebody is, such as a patient number. A city does not, and would only be a hint. */
    private static boolean recognises(TypeDefinition type, Property p) {
        return p.dataType() == PropertyDataType.STRING && (p.primaryKey() || type.matchRules() != null
                && type.matchRules().keys().stream().anyMatch(k -> k.properties().equals(List.of(p.name()))));
    }

    /** Whether the history of a property can be shown. */
    public boolean showsProperty(UUID typeId, String property) {
        if (rules == null) return true;
        TypeDefinition type = types.get(typeId);
        return type != null && (property.startsWith("link:") || type.property(property).map(p -> visibility(type, p.sensitivity()) == Visibility.VISIBLE).orElse(seesEverything(typeId)));
    }

    // Rows ---------------------------------------------------------------------------------------------

    private RowRule rowRule(TypeDefinition type) {
        TypeRule rule = rules == null ? null : rule(type);
        return rule == null ? null : rule.rows();
    }

    public boolean restrictsRows() {
        return rules != null && types.values().stream().anyMatch(t -> !sees(t.id()) || rowRule(t) != null);
    }

    boolean restrictsRowsOf(TypeDefinition type) {
        return rowRule(type) != null;
    }

    /** Condition on rows {@code o} of ontology_objects, starting with AND; empty if all are visible. */
    public String rows() {
        if (rules == null) return "";
        StringBuilder sql = new StringBuilder(" AND (CASE o.object_type_id");
        for (TypeDefinition type : types.values()) {
            RowRule rule = rowRule(type);
            sql.append(" WHEN '").append(type.id()).append("' THEN ").append(!sees(type.id()) ? "FALSE" : rule == null ? "TRUE" : condition(type, rule));
        }
        return sql.append(" ELSE FALSE END)").toString();
    }

    private String condition(TypeDefinition type, RowRule rule) {
        if (rule.property() != null) {
            Property p = type.property(rule.property()).orElse(null);
            // Ids of types and names of the schema only; values are written as literals
            return p == null ? "FALSE" : "(" + rule.values().stream().map(v -> PropertySql.literal(p, v)).collect(Collectors.joining(" OR ")) + ")";
        }
        StringBuilder from = new StringBuilder(), where = new StringBuilder();
        UUID at = type.id();
        String previous = "o.id";
        for (int i = 0; i < rule.path().size(); i++) {
            LinkDefinition link = links.get(rule.path().get(i));
            if (link == null) return "FALSE";
            boolean outgoing = link.sourceTypeId().equals(at);
            if (!outgoing && !link.targetTypeId().equals(at)) return "FALSE";
            String alias = "r" + i;
            from.append(i == 0 ? "" : ", ").append("object_links ").append(alias);
            where.append(i == 0 ? "" : " AND ").append(alias).append(".link_type_id = '").append(link.id()).append("' AND ").append(alias).append(outgoing ? ".source_id = " : ".target_id = ").append(previous);
            previous = alias + (outgoing ? ".target_id" : ".source_id");
            at = outgoing ? link.targetTypeId() : link.sourceTypeId();
        }
        return "EXISTS (SELECT 1 FROM " + from + " WHERE " + where + " AND " + previous + " IN (" + rule.objects().stream().map(id -> "'" + id + "'").collect(Collectors.joining(", ")) + "))";
    }

    /** Fails if a rule names something that the schema does not have. */
    void validate() {
        Map<String, TypeDefinition> byName = types.values().stream().collect(Collectors.toMap(TypeDefinition::name, Function.identity()));
        rules.types().forEach((name, rule) -> {
            TypeDefinition type = byName.get(name);
            if (type == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "There is no object type " + name);
            if (rule.rows() == null) return;
            if (rule.rows().property() != null) {
                if (type.requireProperty(rule.rows().property()).sensitivity() == Sensitivity.IDENTIFYING) {
                    throw new OntologyException(ErrorCode.VALIDATION_FAILED, rule.rows().property() + " is encrypted. Rows cannot be selected by it");
                }
                rule.rows().values().forEach(v -> PropertySql.literal(type.requireProperty(rule.rows().property()), v));
            } else if (condition(type, rule.rows()).equals("FALSE")) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The path of " + name + " does not lead over link types that follow each other");
            }
        });
    }
}
