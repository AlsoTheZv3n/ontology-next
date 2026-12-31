package com.nexoai.ontology.core.pseudonym;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the values that name people in what is about to leave the installation, see docs/language-models.md. Three things count:
 * identifying properties of objects, texts that look like a contact or a number of a person, and values that some object of the
 * workspace has as an identifying property. The last ones are found by their keyed hash, so nothing has to be decrypted.
 */
@Component
@RequiredArgsConstructor
public class Pseudonymiser {

    private static final String NAME = "\\p{Lu}[\\p{L}'’-]+";
    /** The group is what is replaced. */
    private static final Map<String, Pattern> PATTERNS = new LinkedHashMap<>(Map.of(
            "email", Pattern.compile("([\\w.%+-]+@[\\w-]+(?:\\.[\\w-]+)+)"),
            "insuranceNumber", Pattern.compile("(?<![\\d.])(756\\.?\\d{4}\\.?\\d{4}\\.?\\d{2})(?!\\d)"),
            "phone", Pattern.compile("(?<![\\w.+-])((?:\\+\\d{2}|00\\d{2}|0\\d{2})(?:[ /-]?\\(0\\))?(?:[ /-]?\\d{2,4}){2,4})(?![\\w-])"),
            "street", Pattern.compile("(?<!\\p{L})(\\p{Lu}[\\p{L}.-]*(?:strasse|straße|str\\.|gasse|weg|platz|allee|[ ](?:Street|Road|Avenue|Lane))[ ]\\d+[a-z]?)(?!\\w)"),
            "person", Pattern.compile("(?<!\\p{L})(?:Herrn?|Frau|Hr\\.|Fr\\.|Dr\\.|Prof\\.|Mr\\.?|Mrs\\.?|Ms\\.?)[ ](?:(?:med|Dr|Prof)\\.[ ])*(" + NAME + "(?:[ ]" + NAME + ")?)"),
            "birthDate", Pattern.compile("(?i)(?:geb(?:oren)?\\.?|geburtsdatum:?|born|birth|dob:?|\\*)[ ]?(?:am|on)?[ ]?(\\d{1,2}[./]\\d{1,2}[./]\\d{4}|\\d{4}-\\d{2}-\\d{2})")));
    private static final Pattern DAY = Pattern.compile("(\\d{1,2})[./](\\d{1,2})[./](\\d{4})");
    /** Ids and points in time have no names in them. */
    private static final Pattern TECHNICAL = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}|\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z?");
    private static final int LONGEST_NAME = 3, BATCH = 2000, MAX_CHECKED = 40_000;

    private final SchemaCatalog schema;
    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public Pseudonyms start() {
        return new Pseudonyms();
    }

    /** For keeping it with the conversation. */
    public String save(Pseudonyms names) {
        return vault.sealText(mapper.writeValueAsString(names.state()));
    }

    public Pseudonyms load(String saved) {
        return new Pseudonyms(mapper.readValue(vault.openText(saved), Pseudonyms.State.class));
    }

    /** Whether the workspace has data that names people at all. If not, nothing is ever hidden. */
    public boolean needed() {
        return schema.types().stream().anyMatch(t -> !identifying(t).isEmpty());
    }

    private static List<Property> identifying(TypeDefinition type) {
        return type.properties().stream().filter(p -> p.sensitivity() == Sensitivity.IDENTIFYING).toList();
    }

    /** Properties of an object that is part of what will be sent. */
    public void learn(Pseudonyms names, UUID typeId, JsonNode properties) {
        for (Property p : identifying(schema.type(typeId))) values(names, p.name(), properties.path(p.name()));
    }

    private void values(Pseudonyms names, String kind, JsonNode value) {
        if (value.isContainer()) value.forEach(v -> values(names, kind, v));
        else if (!value.isNull() && !value.isMissingNode() && !value.asString().isBlank()) names.add(kind, value.asString(), value.asString());
    }

    /** A text that somebody wrote. */
    public void learn(Pseudonyms names, String text) {
        learn(names, List.of(text));
    }

    /** All texts of a document. What is beyond the length that is checked has to be left out by the caller. */
    public JsonNode checked(Pseudonyms names, JsonNode document) {
        List<String> texts = new ArrayList<>();
        int[] left = {MAX_CHECKED};
        JsonNode kept = collect(document, texts, left);
        learn(names, texts);
        return kept;
    }

    private JsonNode collect(JsonNode node, List<String> texts, int[] left) {
        if (node.isObject()) {
            var kept = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(e -> kept.set(e.getKey(), collect(e.getValue(), texts, left)));
            return kept;
        }
        if (node.isArray()) {
            var kept = JsonNodeFactory.instance.arrayNode();
            node.forEach(e -> kept.add(collect(e, texts, left)));
            return kept;
        }
        if (!node.isString() || TECHNICAL.matcher(node.stringValue()).matches()) return node;
        left[0] -= node.stringValue().length();
        if (left[0] < 0) return JsonNodeFactory.instance.stringNode("[left out: too long]");
        texts.add(node.stringValue());
        return node;
    }

    private void learn(Pseudonyms names, List<String> texts) {
        if (!needed()) return;
        // The value as it would be stored, and how it is written here
        Map<String, String> candidates = new LinkedHashMap<>();
        for (String text : texts) {
            PATTERNS.forEach((kind, pattern) -> {
                for (Matcher m = pattern.matcher(text); m.find(); ) names.add(kind, stored(m.group(1)), m.group(1));
            });
            candidates(text, candidates);
        }
        if (!candidates.isEmpty()) lookUp(names, candidates);
    }

    /** What could be a value in the database, by the way it is written in the text. */
    static void candidates(String text, Map<String, String> found) {
        List<String> words = new ArrayList<>();
        for (String part : text.split("[\\s,;:!?()\\[\\]{}<>«»„“”\"]+")) {
            String word = part.replaceAll("^[.'’*/-]+|[.'’*/-]+$", "");
            if (!word.isEmpty()) words.add(word);
        }
        for (int i = 0; i < words.size(); i++) {
            StringBuilder several = new StringBuilder();
            for (int j = i; j < Math.min(words.size(), i + LONGEST_NAME); j++) {
                String last = words.get(j);
                several.append(j == i ? "" : " ").append(last);
                boolean name = Character.isUpperCase(last.charAt(0)) || Character.isDigit(last.charAt(0));
                if (j > i && !name) continue;
                String candidate = several.toString();
                if (candidate.length() < 2 || candidate.length() < 4 && !name) continue;
                found.putIfAbsent(candidate, candidate);
                if (candidate.endsWith("s") && candidate.length() > 3) found.putIfAbsent(candidate.substring(0, candidate.length() - 1), candidate.substring(0, candidate.length() - 1));
                if (j > i) continue;
                String usual = Character.toUpperCase(candidate.charAt(0)) + (candidate.equals(candidate.toUpperCase()) ? candidate.substring(1).toLowerCase() : candidate.substring(1));
                found.putIfAbsent(usual, candidate);
                found.putIfAbsent(stored(candidate), candidate);
            }
        }
    }

    /** A day as the database has it. */
    private static String stored(String text) {
        Matcher day = DAY.matcher(text);
        return day.matches() ? "%s-%02d-%02d".formatted(day.group(3), Integer.valueOf(day.group(2)), Integer.valueOf(day.group(1))) : text;
    }

    private void lookUp(Pseudonyms names, Map<String, String> candidates) {
        for (TypeDefinition type : schema.types()) {
            record Probe(String property, String value) {}
            List<Probe> probes = new ArrayList<>();
            List<String> forms = new ArrayList<>();
            for (Property p : identifying(type)) {
                if (p.dataType() == PropertyDataType.BOOLEAN) continue;
                for (String candidate : candidates.keySet()) {
                    vault.containing(type.id(), p.name(), JsonNodeFactory.instance.stringNode(candidate)).forEach(form -> {
                        probes.add(new Probe(p.name(), candidate));
                        forms.add(form.toString());
                    });
                }
            }
            for (int from = 0; from < forms.size(); from += BATCH) {
                int offset = from;
                Collection<Long> hits = jdbc.queryForList("SELECT system_known_values(?, CAST(? AS jsonb[]))", Long.class, type.id(), forms.subList(from, Math.min(forms.size(), from + BATCH)).toArray(String[]::new));
                for (long hit : hits) {
                    Probe probe = probes.get(offset + (int) hit - 1);
                    names.add(probe.property(), probe.value(), candidates.get(probe.value()));
                }
            }
        }
    }
}
