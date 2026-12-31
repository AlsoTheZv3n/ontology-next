package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import com.nexoai.ontology.core.vault.FieldVault;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.stream.Collectors;

/** Translates filters and sort properties into SQL on the alias {@code o}. */
public final class PropertySql {

    private PropertySql() {}

    /** Typed value of a property. Its text form is compared byte by byte, so dates sort by time. */
    static String value(Property p) {
        return p.dataType().isNumeric() ? "jsonb_number(" + json(p) + ")" : "jsonb_text(" + json(p) + ") COLLATE \"C\"";
    }

    /** The name is a literal, not a parameter, because the same expression has to appear several times. */
    static String json(Property p) {
        return "(o.properties->'" + p.name().replace("'", "''") + "')";
    }

    public static String where(TypeDefinition type, List<Filter> filters, List<Object> parameters, FieldVault vault) {
        StringBuilder sql = new StringBuilder();
        for (Filter filter : filters) {
            Property property = type.requireProperty(filter.property());
            sql.append(" AND ").append(property.sensitivity() == Sensitivity.IDENTIFYING ? encrypted(type, property, filter, parameters, vault) : condition(property, filter, parameters));
        }
        return sql.toString();
    }

    /** Whether a property has a value, as SQL without parameters. For rules that owners define. */
    public static String literal(Property p, JsonNode value) {
        JsonNode stored = stored(p, value);
        ObjectNode wanted = JsonNodeFactory.instance.objectNode();
        wanted.set(p.name(), stored);
        return "o.properties @> '" + wanted.toString().replace("'", "''") + "'::jsonb";
    }

    /** An encrypted value can be found, but neither compared by size nor searched in. */
    private static String encrypted(TypeDefinition type, Property p, Filter filter, List<Object> parameters, FieldVault vault) {
        JsonNode value = filter.value();
        return switch (filter.operator()) {
            case IS_NULL -> condition(p, filter, parameters);
            case EQUALS -> found(type, p, List.of(stored(p, value)), parameters, vault);
            case NOT_EQUALS -> "NOT " + found(type, p, List.of(stored(p, value)), parameters, vault);
            case IN -> {
                if (value == null || !value.isArray() || value.size() > 1000) throw invalid("IN needs a list of up to 1000 values");
                yield value.isEmpty() ? "FALSE" : found(type, p, value.valueStream().map(v -> stored(p, v)).toList(), parameters, vault);
            }
            default -> throw invalid(p.name() + " is encrypted. It can only be compared with EQUALS, NOT_EQUALS, IN and IS_NULL");
        };
    }

    private static String found(TypeDefinition type, Property p, List<JsonNode> values, List<Object> parameters, FieldVault vault) {
        parameters.add(type.id());
        parameters.add(values.stream().flatMap(v -> vault.containing(type.id(), p.name(), v).stream()).map(JsonNode::toString).toArray(String[]::new));
        return "o.id IN (SELECT system_objects_containing(?, CAST(? AS jsonb[])))";
    }

    private static String condition(Property p, Filter filter, List<Object> parameters) {
        JsonNode value = filter.value();
        return switch (filter.operator()) {
            case IS_NULL -> json(p) + (value != null && value.isBoolean() && !value.booleanValue() ? " IS NOT NULL" : " IS NULL");
            case EQUALS -> contains(p, stored(p, value), parameters);
            case NOT_EQUALS -> "NOT (" + contains(p, stored(p, value), parameters) + ")";
            case IN -> {
                if (value == null || !value.isArray() || value.size() > 1000) {
                    throw invalid("IN needs a list of up to 1000 values");
                }
                if (value.isEmpty()) yield "FALSE";
                if (p.dataType() == PropertyDataType.CODED) {
                    yield "(" + value.valueStream().map(v -> contains(p, stored(p, v), parameters)).collect(Collectors.joining(" OR ")) + ")";
                }
                parameters.add(value.valueStream().map(v -> stored(p, v).toString()).toArray(String[]::new));
                yield json(p) + " = ANY(CAST(? AS jsonb[]))";
            }
            case CONTAINS -> containsPart(p, value, parameters);
            case GREATER_THAN -> compare(p, ">", value, parameters);
            case GREATER_OR_EQUAL -> compare(p, ">=", value, parameters);
            case LESS_THAN -> compare(p, "<", value, parameters);
            case LESS_OR_EQUAL -> compare(p, "<=", value, parameters);
        };
    }

    /** Containment uses the index on properties, unlike an equality test on one property. */
    private static String contains(Property p, JsonNode value, List<Object> parameters) {
        parameters.add("{" + quoted(p.name()) + ":" + value + "}");
        // Containment of a list or an object would also match larger ones
        boolean exact = value.isContainer() && p.dataType() != PropertyDataType.CODED;
        if (exact) parameters.add(value.toString());
        return "o.properties @> ?::jsonb" + (exact ? " AND " + json(p) + " = ?::jsonb" : "");
    }

    private static String containsPart(Property p, JsonNode value, List<Object> parameters) {
        if (value == null || value.isNull()) throw invalid("CONTAINS needs a value");
        if (p.dataType() == PropertyDataType.ARRAY || p.dataType() == PropertyDataType.JSON) {
            parameters.add(value.isContainer() ? value.toString() : "[" + value + "]");
            return json(p) + " @> ?::jsonb";
        }
        if (p.dataType().isNumeric() || !p.dataType().isOrdered()) throw invalid("CONTAINS does not apply to " + p.name());
        String escaped = value.asString("").replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        parameters.add("%" + escaped + "%");
        return "jsonb_text(" + json(p) + ") ILIKE ?";
    }

    private static String compare(Property p, String operator, JsonNode value, List<Object> parameters) {
        if (!p.dataType().isOrdered()) throw invalid(p.name() + " has no order");
        JsonNode stored = stored(p, value);
        parameters.add(p.dataType().isNumeric() ? stored.decimalValue() : stored.asString());
        return value(p) + " " + operator + " ?";
    }

    private static JsonNode stored(Property p, JsonNode value) {
        if (value == null || value.isNull()) throw invalid("Compare with null by using IS_NULL");
        try {
            if (p.dataType() == PropertyDataType.CODED) return coded(value);
            // An unknown enum value is a valid question with an empty answer
            return p.dataType() == PropertyDataType.ENUM && value.isString() ? value : PropertyValidator.toStored(p, value);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
    }

    /** A code alone, or with its system. The text next to it does not matter. */
    private static JsonNode coded(JsonNode value) {
        ObjectNode wanted = JsonNodeFactory.instance.objectNode();
        if (value.isString()) return wanted.put("code", value.stringValue());
        if (!value.isObject() || !value.path("code").isString()) throw invalid("Compare a code with text, or with {system, code}");
        if (value.path("system").isString()) wanted.put("system", value.path("system").stringValue());
        return wanted.put("code", value.path("code").stringValue());
    }

    private static String quoted(String name) {
        return "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, "Invalid filter: " + message);
    }
}
