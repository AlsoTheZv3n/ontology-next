package com.nexoai.ontology.core.gdpr;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Removes a person from JSON documents. A JSON object that contains one of the identifiers loses the
 * identifier and the other personal fields next to it, such as name and phone number.
 */
final class Redactor {

    static final String ERASED = "[erased]";

    /** Names of fields that describe a person, without case and separators. */
    private static final Set<String> PERSONAL_FIELDS = Set.of("name", "firstname", "lastname", "givenname", "familyname",
            "fullname", "displayname", "email", "phone", "mobile", "fax", "address", "street", "birthday", "birthdate",
            "dateofbirth", "ssn", "ahv");

    private final List<String> identifiers;
    private final boolean partial;

    /** @param partial also match values that merely contain an identifier */
    Redactor(Collection<String> identifiers, boolean partial) {
        this.identifiers = identifiers.stream().map(i -> i.trim().toLowerCase(Locale.ROOT)).toList();
        this.partial = partial;
    }

    /** @param fields top-level properties that change */
    record Result(ObjectNode document, Set<String> fields) {}

    Result redact(ObjectNode document) {
        ObjectNode redacted = object(document);
        Set<String> fields = new TreeSet<>(document.propertyNames()).stream()
                .filter(name -> !document.get(name).equals(redacted.get(name))).collect(Collectors.toCollection(TreeSet::new));
        return new Result(redacted, fields);
    }

    private JsonNode any(JsonNode node) {
        if (node.isObject()) return object((ObjectNode) node);
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> copy.add(any(element)));
            return copy;
        }
        return matches(node) ? JsonNodeFactory.instance.stringNode(ERASED) : node;
    }

    private ObjectNode object(ObjectNode node) {
        boolean aboutThePerson = node.valueStream().anyMatch(this::matches);
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        node.properties().forEach(e -> {
            String name = e.getKey().toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
            boolean personal = aboutThePerson && PERSONAL_FIELDS.contains(name) && !e.getValue().isNull();
            copy.set(e.getKey(), personal ? JsonNodeFactory.instance.stringNode(ERASED) : any(e.getValue()));
        });
        return copy;
    }

    private boolean matches(JsonNode value) {
        return value.isValueNode() && !value.isNull() && matches(value.asString(""));
    }

    private boolean matches(String value) {
        String text = value.trim().toLowerCase(Locale.ROOT);
        return identifiers.stream().anyMatch(i -> partial ? text.contains(i) : text.equals(i));
    }
}
