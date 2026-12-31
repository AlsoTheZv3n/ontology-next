package com.nexoai.ontology.core.json;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Makes documents of unknown origin fit into a jsonb column, for logs of what was refused. */
public final class StorableJson {

    private StorableJson() {}

    /** Replaces what PostgreSQL cannot store, NUL characters and lone surrogates, with U+FFFD. */
    public static JsonNode clean(JsonNode node) {
        if (node.isString()) return JsonNodeFactory.instance.stringNode(clean(node.stringValue()));
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> copy.add(clean(element)));
            return copy;
        }
        if (!node.isObject()) return node;
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        node.properties().forEach(e -> copy.set(clean(e.getKey()), clean(e.getValue())));
        return copy;
    }

    public static String clean(String text) {
        if (text == null) return null;
        StringBuilder clean = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1));
            if (pair) {
                i++;
                continue;
            }
            if (c != 0 && !Character.isSurrogate(c)) continue;
            if (clean == null) clean = new StringBuilder(text);
            clean.setCharAt(i, '\uFFFD');
        }
        return clean == null ? text : clean.toString();
    }
}
