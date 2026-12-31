package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.object.ObjectQuery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the JSON schema of tool arguments. */
public final class ToolSchema {

    private final Map<String, Object> properties = new LinkedHashMap<>();
    private final List<String> required = new ArrayList<>();

    private ToolSchema() {}

    public static ToolSchema object() {
        return new ToolSchema();
    }

    public ToolSchema required(String name, String type, String description) {
        required.add(name);
        return optional(name, type, description);
    }

    public ToolSchema optional(String name, String type, String description) {
        return property(name, Map.of("type", type, "description", description));
    }

    public ToolSchema choice(String name, Object[] values, String description) {
        return property(name, Map.of("type", "string", "enum", names(values), "description", description));
    }

    public ToolSchema property(String name, Map<String, Object> schema) {
        properties.put(name, schema);
        return this;
    }

    public ToolSchema filters() {
        return property("filters", Map.of("type", "array", "description", "All of them have to match",
                "items", Map.of("type", "object", "required", List.of("property", "operator"), "properties", Map.of(
                        "property", Map.of("type", "string"),
                        "operator", Map.of("type", "string", "enum", names(ObjectQuery.Operator.values())),
                        "value", Map.of("description", "Value to compare with; a list for IN; omitted for IS_NULL")))));
    }

    private static List<String> names(Object[] values) {
        return Arrays.stream(values).map(Object::toString).toList();
    }

    public Map<String, Object> build() {
        return Map.of("type", "object", "properties", properties, "required", required);
    }
}
