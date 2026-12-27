package com.nexoai.ontology.core.entityresolution;

import org.apache.commons.codec.language.Soundex;
import tools.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Coarse keys of an object. Only objects that share a key are compared for duplicates, and the keys
 * are indexed, so finding candidates does not depend on the number of objects.
 */
public final class BlockingKeys {

    static final List<String> IDENTITY_FIELDS = List.of(
            "email", "phone", "vat", "vat_number", "tax_id", "externalId", "external_id");
    static final List<String> NAME_FIELDS = List.of(
            "name", "displayName", "display_name", "title", "full_name", "company_name");

    private static final Soundex SOUNDEX = new Soundex();

    private BlockingKeys() {}

    public static Set<String> of(JsonNode properties) {
        Set<String> keys = new TreeSet<>();
        for (String field : IDENTITY_FIELDS) {
            String value = normalize(field, text(properties, field));
            if (!value.isEmpty()) keys.add(limit(field + ":" + value));
        }
        for (String field : NAME_FIELDS) {
            String value = letters(text(properties, field));
            if (!value.isEmpty()) keys.add("name:" + soundex(value));
        }
        return keys;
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

    private static String letters(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("[^\\p{L}\\p{N} ]", "").trim()
                .toLowerCase(Locale.ROOT);
    }

    /** Soundex of the first word; names outside a-z fall back to their first letters. */
    private static String soundex(String name) {
        String word = name.split(" ")[0];
        if (word.matches("[a-z]+")) return SOUNDEX.encode(word);
        return word.substring(0, Math.min(3, word.length()));
    }

    private static String limit(String key) {
        return key.length() > 200 ? key.substring(0, 200) : key;
    }
}
