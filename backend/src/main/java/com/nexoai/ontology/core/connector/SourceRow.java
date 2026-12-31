package com.nexoai.ontology.core.connector;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * A record as a source delivers it.
 *
 * @param externalId id of the record at the source, or null if it has none
 */
public record SourceRow(String externalId, ObjectNode fields) {

    /** Reads the id from one or more fields; null if one of them is empty. */
    public static SourceRow of(ObjectNode fields, List<String> idFields) {
        List<String> parts = new ArrayList<>();
        for (String field : idFields) {
            JsonNode value = value(fields, field);
            String text = value == null || value.isNull() || value.isContainer() ? "" : value.asString("").trim();
            if (text.isEmpty()) return new SourceRow(null, fields);
            parts.add(text);
        }
        return new SourceRow(parts.isEmpty() ? null : String.join("|", parts), fields);
    }

    /** The value of a field, or of a nested field such as {@code address.city}. Null if there is none. */
    public static JsonNode value(ObjectNode fields, String name) {
        JsonNode exact = fields.get(name);
        if (exact != null) return exact;
        JsonNode node = fields;
        for (String part : name.split("\\.")) {
            node = node == null ? null : node.isArray() && part.matches("\\d{1,9}") ? node.get(Integer.parseInt(part)) : node.get(part);
        }
        return node;
    }
}
