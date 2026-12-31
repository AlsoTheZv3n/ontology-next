package com.nexoai.ontology.core.crypto;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Encrypts single values inside a JSON configuration. Secret fields are given as paths such as
 * {@code password} or {@code headers.*}, where {@code *} stands for any name or list position.
 */
@Component
@RequiredArgsConstructor
public class SecretFields {

    /** What an API shows in place of a secret, and accepts for "leave it as it is". */
    public static final String MASK = "********";
    private static final String SEALED = "enc:v1:";

    private final CryptoService crypto;

    /** Encrypts what a caller entered. */
    public <T extends JsonNode> T seal(T document, Collection<String> paths) {
        return map(document, paths, value -> {
            if (value.isEmpty()) return value;
            if (value.startsWith(SEALED) || value.equals(MASK)) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Enter the secret itself");
            }
            return SEALED + crypto.encrypt(value);
        });
    }

    public <T extends JsonNode> T open(T document, Collection<String> paths) {
        return map(document, paths, value -> value.startsWith(SEALED) ? crypto.decrypt(value.substring(SEALED.length())) : value);
    }

    public <T extends JsonNode> T mask(T document, Collection<String> paths) {
        return map(document, paths, value -> value.isEmpty() ? value : MASK);
    }

    /** Encrypts plain values and values under an older key again; for data that is already stored. */
    public <T extends JsonNode> T reseal(T document, Collection<String> paths) {
        return map(document, paths, value -> {
            if (value.isEmpty()) return value;
            if (!value.startsWith(SEALED)) return SEALED + crypto.encrypt(value);
            String encrypted = value.substring(SEALED.length());
            return crypto.usesActiveKey(encrypted) ? value : SEALED + crypto.encrypt(crypto.decrypt(encrypted));
        });
    }

    /**
     * Encrypts a changed configuration. A secret that is masked or left out keeps its stored value; an
     * empty one is removed.
     */
    public ObjectNode sealChanged(ObjectNode changed, ObjectNode stored, Collection<String> paths) {
        ObjectNode result = changed.deepCopy();
        for (String path : paths) merge(result, stored, path.split("\\."), 0);
        return map(result, paths, value -> value.startsWith(SEALED) ? value : SEALED + crypto.encrypt(value));
    }

    /** Whether {@link #sealChanged} would take over a stored secret. */
    public boolean keepsSecret(ObjectNode changed, ObjectNode stored, Collection<String> paths) {
        ObjectNode merged = changed.deepCopy();
        for (String path : paths) merge(merged, stored, path.split("\\."), 0);
        boolean[] kept = {false};
        map(merged, paths, value -> {
            kept[0] |= value.startsWith(SEALED);
            return value;
        });
        return kept[0];
    }

    private static void merge(JsonNode changed, JsonNode stored, String[] path, int depth) {
        if (!(changed instanceof ObjectNode target) || stored == null || !stored.isObject()) return;
        String name = path[depth];
        boolean leaf = depth == path.length - 1;
        for (Map.Entry<String, JsonNode> entry : stored.properties()) {
            if (!name.equals("*") && !name.equals(entry.getKey())) continue;
            JsonNode current = target.get(entry.getKey());
            if (!leaf) {
                if (current == null && !name.equals("*")) target.set(entry.getKey(), entry.getValue());
                else merge(current, entry.getValue(), path, depth + 1);
            } else if (current != null && current.isString() && current.stringValue().equals(MASK)
                    || current == null && !name.equals("*")) {
                target.set(entry.getKey(), entry.getValue());
            }
        }
        if (leaf) {
            for (Map.Entry<String, JsonNode> entry : target.deepCopy().properties()) {
                if (!name.equals("*") && !name.equals(entry.getKey())) continue;
                String value = entry.getValue().asString("");
                boolean typedCiphertext = value.startsWith(SEALED) && !entry.getValue().equals(stored.get(entry.getKey()));
                if (value.equals(MASK) || typedCiphertext) {
                    throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Enter a value for " + entry.getKey());
                }
                if (value.isEmpty()) target.remove(entry.getKey());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends JsonNode> T map(T document, Collection<String> paths, UnaryOperator<String> function) {
        JsonNode result = document;
        for (String path : paths) result = map(result, path.split("\\."), 0, function);
        return (T) result;
    }

    private static JsonNode map(JsonNode node, String[] path, int depth, UnaryOperator<String> function) {
        if (node == null) return null;
        if (depth == path.length) {
            return node.isValueNode() && !node.isNull() ? JsonNodeFactory.instance.stringNode(function.apply(node.asString())) : node;
        }
        String name = path[depth];
        if (node.isArray() && name.equals("*")) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> copy.add(map(element, path, depth + 1, function)));
            return copy;
        }
        if (!node.isObject()) return node;
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        node.properties().forEach(e -> copy.set(e.getKey(), name.equals("*") || name.equals(e.getKey())
                ? map(e.getValue(), path, depth + 1, function) : e.getValue()));
        return copy;
    }
}
