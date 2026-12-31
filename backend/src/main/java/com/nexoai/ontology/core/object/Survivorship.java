package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Decides which value an object gets when several sources deliver it. A value that a person entered stays.
 * Otherwise the source counts that the {@link MatchRules} of the type name first for the property, then the
 * one with the lowest priority number.
 */
@Component
@RequiredArgsConstructor
class Survivorship {

    /** What a source says about an object. {@code dataSourceId} and {@code name} are null for ids given to the API. */
    record Statement(UUID objectId, UUID dataSourceId, String name, int priority, JsonNode properties) {}

    private static final int DEFAULT_PRIORITY = 100;
    private static final int NOT_LISTED = 1_000_000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final FieldVault vault;

    Map<UUID, List<Statement>> statements(Collection<UUID> objectIds) {
        Map<UUID, List<Statement>> found = new HashMap<>();
        if (objectIds.isEmpty()) return found;
        jdbc.query("""
                SELECT s.object_id, s.data_source_id, d.api_name, COALESCE(d.priority, 100), s.properties
                  FROM object_sources s LEFT JOIN data_source_definitions d ON d.id = s.data_source_id
                 WHERE s.object_id = ANY(?) AND NOT s.suppressed ORDER BY s.id
                """, rs -> {
            Statement s = new Statement(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getInt(4), vault.read(rs.getString(5)));
            found.computeIfAbsent(s.objectId(), k -> new ArrayList<>()).add(s);
        }, (Object) objectIds.toArray(UUID[]::new));
        return found;
    }

    Statement own(UUID dataSourceId) {
        if (dataSourceId == null) return new Statement(null, null, null, DEFAULT_PRIORITY, null);
        return jdbc.queryForObject("SELECT api_name, priority FROM data_source_definitions WHERE id = ?",
                (rs, i) -> new Statement(null, dataSourceId, rs.getString(1), rs.getInt(2), null), dataSourceId);
    }

    private static int rank(TypeDefinition type, String property, Statement s) {
        List<String> listed = type.matchRules() == null ? List.of() : type.matchRules().priority().getOrDefault(property, List.of());
        int place = s.name() == null ? -1 : listed.indexOf(s.name());
        return place >= 0 ? place : NOT_LISTED + s.priority();
    }

    /**
     * What a source changes in an object: only what it says differently than before, so that edits made here
     * survive until the source changes the same property, and only where no better source has a value.
     */
    JsonNode change(TypeDefinition type, JsonNode before, JsonNode after, Statement own, List<Statement> others) {
        ObjectNode change = JsonNodeFactory.instance.objectNode();
        TreeSet<String> names = new TreeSet<>(after.propertyNames());
        names.addAll(before.propertyNames());
        for (String name : names) {
            JsonNode value = after.get(name);
            if (value == null ? !before.has(name) : value.equals(before.get(name))) continue;
            Optional<Statement> best = others.stream().filter(s -> has(s.properties(), name)).min(Comparator.comparingInt(s -> rank(type, name, s)));
            if (best.isPresent() && rank(type, name, best.get()) < rank(type, name, own)) continue;
            if (value != null && !value.isNull()) change.set(name, value);
            else change.set(name, best.map(s -> stored(type, name, s.properties().get(name))).orElse(JsonNodeFactory.instance.nullNode()));
        }
        return change;
    }

    /** What a source changes in an object that it did not know before. What a person entered stays. */
    JsonNode contribute(TypeDefinition type, ObjectNode current, JsonNode state, Statement own, List<Statement> others) {
        ObjectNode change = (ObjectNode) change(type, JsonNodeFactory.instance.objectNode(), state, own, others);
        List.copyOf(change.propertyNames()).stream().filter(name -> entered(type, name, current, others)).forEach(change::remove);
        return change;
    }

    /**
     * What an object loses when a source no longer has it: the values that only this source delivered. Values that a person
     * changed since stay, and where another source has a value, that one takes its place.
     */
    JsonNode withdraw(TypeDefinition type, ObjectNode current, JsonNode gone, Statement own, List<Statement> others) {
        ObjectNode before = JsonNodeFactory.instance.objectNode();
        gone.properties().stream().filter(p -> has(gone, p.getKey()) && Objects.equals(current.get(p.getKey()), stored(type, p.getKey(), p.getValue())))
                .forEach(p -> before.set(p.getKey(), p.getValue()));
        return change(type, before, JsonNodeFactory.instance.objectNode(), own, others);
    }

    /** The properties of an object that takes over another one. */
    ObjectNode combine(TypeDefinition type, ObjectNode winner, List<Statement> aboutWinner, ObjectNode loser, List<Statement> aboutLoser) {
        ObjectNode combined = winner.deepCopy();
        TreeSet<String> names = new TreeSet<>(winner.propertyNames());
        names.addAll(loser.propertyNames());
        for (String name : names) {
            if (entered(type, name, winner, aboutWinner)) continue;
            if (entered(type, name, loser, aboutLoser)) {
                combined.set(name, loser.get(name));
                continue;
            }
            Stream.concat(aboutWinner.stream(), aboutLoser.stream()).filter(s -> has(s.properties(), name) && stored(type, name, s.properties().get(name)) != null)
                    .min(Comparator.comparingInt(s -> rank(type, name, s)))
                    .ifPresent(s -> combined.set(name, stored(type, name, s.properties().get(name))));
        }
        return combined;
    }

    /** Whether the value comes from a person: no source says the same. */
    private boolean entered(TypeDefinition type, String name, ObjectNode properties, List<Statement> statements) {
        JsonNode value = properties.get(name);
        return value != null && statements.stream().noneMatch(s -> has(s.properties(), name) && value.equals(stored(type, name, s.properties().get(name))));
    }

    private static boolean has(JsonNode properties, String name) {
        JsonNode value = properties.get(name);
        return value != null && !value.isNull();
    }

    /** The form in which the object keeps the value; null if it does not fit the type any more. */
    private JsonNode stored(TypeDefinition type, String name, JsonNode value) {
        try {
            return type.property(name).map(p -> PropertyValidator.toStored(p, value)).map(v -> mapper.readTree(v.toString())).orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
