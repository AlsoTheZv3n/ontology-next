package com.nexoai.ontology.core.versioning;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Earlier states of objects. They are written by {@code ObjectWriter} with every change. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ObjectHistoryService {

    public record Entry(UUID id, String operation, long version, int schemaVersion, JsonNode properties,
                        Instant validFrom, Instant validTo, String changeSource, String changedBy) {}

    /** {@code changed} maps a property to its value before and after. */
    public record Difference(ObjectNode added, ObjectNode removed, ObjectNode changed) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final FieldVault vault;

    public List<Entry> history(UUID objectId, int limit) {
        List<Entry> entries = jdbc.query("SELECT * FROM object_history WHERE object_id = ?"
                + " ORDER BY valid_from DESC, object_version DESC LIMIT ?", (rs, i) -> new Entry(rs.getObject("id", UUID.class),
                rs.getString("operation"), rs.getLong("object_version"), rs.getInt("schema_version"),
                vault.read(rs.getString("properties")), rs.getObject("valid_from", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(rs.getObject("valid_to", OffsetDateTime.class)).map(OffsetDateTime::toInstant).orElse(null),
                rs.getString("change_source"), rs.getString("changed_by")), objectId, Math.clamp(limit, 1, 200));
        if (entries.isEmpty()) throw OntologyException.notFound("Object", objectId);
        return entries;
    }

    /** The type of an object, whether it is active, deleted or merged. */
    public Optional<UUID> typeOf(UUID objectId) {
        return Optional.ofNullable(typesOf(List.of(objectId)).get(objectId));
    }

    public Map<UUID, UUID> typesOf(Collection<UUID> objectIds) {
        Map<UUID, UUID> types = new HashMap<>();
        if (!objectIds.isEmpty()) {
            jdbc.query("SELECT id, object_type_id FROM ontology_objects WHERE id = ANY(?)", rs -> { types.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)); },
                    (Object) objectIds.toArray(UUID[]::new));
        }
        return types;
    }

    /** The object as it was at a point in time; empty if it did not exist then. */
    public Optional<OntologyObject> asOf(UUID objectId, Instant at) {
        return jdbc.query("""
                SELECT h.*, o.object_type_id, t.api_name, o.created_at FROM object_history h
                  JOIN ontology_objects o ON o.id = h.object_id JOIN object_types t ON t.id = o.object_type_id
                 WHERE h.object_id = ? AND h.valid_from <= ? AND (h.valid_to IS NULL OR h.valid_to > ?)
                   AND h.operation <> 'DELETE'
                 ORDER BY h.valid_from DESC LIMIT 1
                """, (rs, i) -> OntologyObject.builder().id(objectId)
                .objectTypeId(rs.getObject("object_type_id", UUID.class)).objectTypeName(rs.getString("api_name"))
                .properties(vault.read(rs.getString("properties"))).version(rs.getLong("object_version"))
                .schemaVersion(rs.getInt("schema_version"))
                .createdAt(rs.getObject("created_at", OffsetDateTime.class).toInstant())
                .updatedAt(rs.getObject("valid_from", OffsetDateTime.class).toInstant()).build(),
                objectId, at.atOffset(ZoneOffset.UTC), at.atOffset(ZoneOffset.UTC)).stream().findFirst();
    }

    public Difference difference(UUID objectId, Instant from, Instant to) {
        JsonNode before = asOf(objectId, from).map(OntologyObject::getProperties).orElseGet(mapper::createObjectNode);
        JsonNode after = asOf(objectId, to).map(OntologyObject::getProperties).orElseGet(mapper::createObjectNode);
        Difference difference = new Difference(mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode());
        after.properties().forEach(e -> {
            JsonNode earlier = before.get(e.getKey());
            if (earlier == null) {
                difference.added().set(e.getKey(), e.getValue());
            } else if (!earlier.equals(e.getValue())) {
                difference.changed().putObject(e.getKey()).<ObjectNode>set("before", earlier).set("after", e.getValue());
            }
        });
        before.properties().forEach(e -> {
            if (!after.has(e.getKey())) difference.removed().set(e.getKey(), e.getValue());
        });
        return difference;
    }
}
