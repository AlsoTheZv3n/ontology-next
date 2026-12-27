package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** The configuration of a data source, with readable secrets. */
public record ConnectorConfig(ObjectNode values) {

    /** Without the values, some of which are secret. */
    @Override
    public String toString() {
        return "ConnectorConfig" + values.propertyNames();
    }

    /** Null if absent or blank. */
    public String text(String name) {
        String value = values.path(name).asString("").trim();
        return value.isEmpty() ? null : value;
    }

    public String text(String name, String otherwise) {
        String value = text(name);
        return value == null ? otherwise : value;
    }

    public String required(String name) {
        String value = text(name);
        if (value == null) throw invalid(name + " is required");
        return value;
    }

    public int number(String name, int otherwise, int min, int max) {
        JsonNode value = values.path(name);
        if (value.isMissingNode() || value.isNull()) return otherwise;
        int number = value.asInt(Integer.MIN_VALUE);
        if (number < min || number > max) throw invalid(name + " has to be between " + min + " and " + max);
        return number;
    }

    public boolean flag(String name, boolean otherwise) {
        return values.path(name).asBoolean(otherwise);
    }

    /** One or more names, as a JSON list or separated by commas. */
    public List<String> names(String name) {
        JsonNode value = values.path(name);
        Stream<String> names = value.isArray() ? value.valueStream().map(v -> v.asString(""))
                : Arrays.stream(value.asString("").split(","));
        return names.map(String::trim).filter(n -> !n.isEmpty()).toList();
    }

    public ConnectorConfig section(String name) {
        return new ConnectorConfig(values.path(name) instanceof ObjectNode section ? section : JsonNodeFactory.instance.objectNode());
    }

    public Map<String, String> entries() {
        Map<String, String> entries = new LinkedHashMap<>();
        values.properties().forEach(e -> entries.put(e.getKey(), e.getValue().asString("")));
        return entries;
    }

    public static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
