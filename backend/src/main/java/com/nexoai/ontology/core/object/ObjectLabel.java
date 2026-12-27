package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import tools.jackson.databind.JsonNode;

import java.util.List;

/** The name under which an object is shown. */
public final class ObjectLabel {

    private static final List<String> PROPERTIES = List.of("name", "displayName", "title", "label");

    private ObjectLabel() {}

    public static String of(OntologyObject object) {
        return of(object.getProperties(), object.getObjectTypeName());
    }

    public static String of(JsonNode properties, String typeName) {
        return PROPERTIES.stream().map(properties::path).filter(v -> v.isString() && !v.stringValue().isBlank()).map(JsonNode::stringValue)
                .findFirst().orElse(typeName);
    }
}
