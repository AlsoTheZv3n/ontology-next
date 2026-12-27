package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.MatchRules.Normalization;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Coarse keys of an object. Only objects that share a key are compared for duplicates, and the keys
 * are indexed, so finding candidates does not depend on the number of objects.
 */
public final class BlockingKeys {

    /** For types without rules of their own. */
    static final List<String> IDENTITY_FIELDS = List.of(
            "email", "phone", "vat", "vat_number", "tax_id", "externalId", "external_id");
    static final List<String> NAME_FIELDS = List.of(
            "name", "displayName", "display_name", "title", "full_name", "company_name");

    private BlockingKeys() {}

    /** @param rules of the type, or null */
    public static Set<String> of(JsonNode properties, MatchRules rules) {
        Set<String> keys = new TreeSet<>();
        if (rules != null) {
            for (MatchRules.Key key : rules.keys()) {
                String value = value(properties, key);
                if (value != null) keys.add(limit(String.join("+", key.properties()) + ":" + value));
            }
            // Within a common object, the links lead to the candidates
            if (rules.similarity() != null && rules.similarity().within() == null) {
                String name = Names.normalize(text(properties, rules.similarity().property()), rules.similarity().normalization());
                if (!name.isEmpty()) keys.add("name:" + Names.sound(name));
            }
            return keys;
        }
        for (String field : IDENTITY_FIELDS) {
            String value = normalize(field, text(properties, field));
            if (!value.isEmpty()) keys.add(limit(field + ":" + value));
        }
        for (String field : NAME_FIELDS) {
            String value = Names.normalize(text(properties, field), Normalization.NONE);
            if (!value.isEmpty()) keys.add("name:" + Names.sound(value));
        }
        return keys;
    }

    /** The values of a key in comparable form; null if one is missing. */
    static String value(JsonNode properties, MatchRules.Key key) {
        StringBuilder all = new StringBuilder();
        for (String property : key.properties()) {
            String value = normalize(property, text(properties, property));
            if (value.isEmpty()) return null;
            all.append(all.isEmpty() ? "" : "|").append(value);
        }
        return all.toString();
    }

    static String text(JsonNode properties, String field) {
        JsonNode value = properties == null ? null : properties.get(field);
        return value == null || !value.isValueNode() || value.isNull() ? "" : value.asString("");
    }

    /** Form in which two values of an identity field are compared. */
    static String normalize(String field, String value) {
        String text = value.trim().toLowerCase(Locale.ROOT);
        return field.equals("phone") ? text.replaceAll("[^0-9+]", "").replaceFirst("^00", "+") : text;
    }

    private static String limit(String key) {
        return key.length() > 200 ? key.substring(0, 200) : key;
    }
}
