package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQuery.Operator;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Reads arguments that a model produced. Errors are phrased so that the model can correct them. */
public final class ToolArguments {

    private ToolArguments() {}

    public static String text(JsonNode arguments, String name) {
        String value = arguments.path(name).asString("");
        if (value.isBlank()) throw invalid("The argument " + name + " is missing");
        return value;
    }

    public static String optionalText(JsonNode arguments, String name) {
        String value = arguments.path(name).asString("");
        return value.isBlank() ? null : value;
    }

    public static UUID id(JsonNode arguments, String name) {
        try {
            return UUID.fromString(text(arguments, name));
        } catch (IllegalArgumentException e) {
            throw invalid("The argument " + name + " is not an id");
        }
    }

    public static <E extends Enum<E>> E choice(Class<E> type, JsonNode arguments, String name, E fallback) {
        String value = optionalText(arguments, name);
        if (value == null && fallback != null) return fallback;
        try {
            return Enum.valueOf(type, String.valueOf(value).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw invalid("The argument " + name + " has to be one of " + List.of(type.getEnumConstants()));
        }
    }

    public static List<Filter> filters(JsonNode arguments) {
        return arguments.path("filters").valueStream().map(f -> new Filter(text(f, "property"),
                choice(Operator.class, f, "operator", null), f.get("value"))).toList();
    }

    public static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
