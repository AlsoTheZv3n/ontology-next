package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Reads objects by key. Deleted objects are never returned; the id of an object that was merged
 * leads to the object it was merged into.
 */
@Repository
@RequiredArgsConstructor
public class ObjectStore {

    static final String SELECT = """
            SELECT o.id, o.object_type_id, t.api_name AS type_name, o.properties, o.version, o.schema_version,
                   o.created_at, o.updated_at
            """;
    static final String FROM = " FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id ";

    private static final String EFFECTIVE_ID = """
            WITH RECURSIVE chain(id, merged_into, hops) AS (
                SELECT id, merged_into, 0 FROM ontology_objects WHERE id = ?
                UNION ALL
                SELECT o.id, o.merged_into, c.hops + 1 FROM chain c JOIN ontology_objects o ON o.id = c.merged_into
                 WHERE c.hops < 20
            )
            SELECT id FROM chain WHERE merged_into IS NULL
            """;

    private final JdbcTemplate jdbc;
    private final FieldVault vault;

    public OntologyObject get(UUID id) {
        return find(id).orElseThrow(() -> OntologyException.notFound("Object", id));
    }

    public Optional<OntologyObject> find(UUID id) {
        return jdbc.query(SELECT + FROM + "WHERE o.deleted_at IS NULL AND o.id = (" + EFFECTIVE_ID + ")", row(), id)
                .stream().findFirst();
    }

    /** Locks the row until the end of the transaction, so that changes to one object queue up. */
    OntologyObject getForUpdate(UUID id) {
        return jdbc.query(SELECT + FROM + "WHERE o.deleted_at IS NULL AND o.id = (" + EFFECTIVE_ID + ") FOR UPDATE OF o",
                row(), id).stream().findFirst().orElseThrow(() -> OntologyException.notFound("Object", id));
    }

    public Map<UUID, OntologyObject> byIds(Collection<UUID> ids) {
        return byIds(ids, "");
    }

    Map<UUID, OntologyObject> byIdsForUpdate(Collection<UUID> ids) {
        return byIds(ids, " ORDER BY o.id FOR UPDATE OF o");
    }

    private Map<UUID, OntologyObject> byIds(Collection<UUID> ids, String suffix) {
        Map<UUID, OntologyObject> found = new LinkedHashMap<>();
        if (ids.isEmpty()) return found;
        jdbc.query(SELECT + FROM + "WHERE o.deleted_at IS NULL AND o.id = ANY(?)" + suffix, row(),
                (Object) ids.toArray(UUID[]::new)).forEach(o -> found.put(o.getId(), o));
        return found;
    }

    /**
     * Keeps objects from being merged and deleted until the end of the transaction, before something is attached to them. Without
     * this, a merge at the same moment moves everything but the new part, which stays with an object that nobody sees.
     *
     * @return for each id the object that has it now, which is another one after a merge; nothing for those that no longer exist
     */
    public Map<UUID, UUID> hold(Collection<UUID> ids) {
        Map<UUID, UUID> held = new HashMap<>();
        ids.forEach(id -> held.put(id, id));
        for (Set<UUID> open = new HashSet<>(ids); !open.isEmpty(); ) {
            Map<UUID, UUID> moved = new HashMap<>();
            // The lock that a foreign key takes as well. In one order, so that two writers do not wait for each other
            jdbc.query("SELECT id, merged_into, deleted_at FROM ontology_objects WHERE id = ANY(?) ORDER BY id FOR KEY SHARE", rs -> {
                if (rs.getObject(3) != null) moved.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
            }, (Object) open.toArray(UUID[]::new));
            held.replaceAll((id, now) -> moved.containsKey(now) ? moved.get(now) : now);
            open = moved.values().stream().filter(Objects::nonNull).collect(Collectors.toSet());
        }
        held.values().removeIf(Objects::isNull);
        return held;
    }

    /** Finds an object by the id it has at a source. {@code dataSourceId} is null for ids given to the API. */
    public Optional<OntologyObject> byExternalId(UUID typeId, UUID dataSourceId, String externalId) {
        return jdbc.query(SELECT + FROM + """
                JOIN object_sources s ON s.object_id = o.id
                 WHERE o.deleted_at IS NULL AND s.object_type_id = ? AND s.external_id = ANY(?)
                   AND s.data_source_id IS NOT DISTINCT FROM ?::uuid
                """, row(), typeId, vault.externalIds(typeId, List.of(externalId)).stored(), dataSourceId).stream().findFirst();
    }

    /** Ids of active objects of a type by the value of their primary-key property. */
    Map<String, UUID> byPrimaryKeys(UUID typeId, Collection<String> keys) {
        Map<String, UUID> found = new LinkedHashMap<>();
        if (keys.isEmpty()) return found;
        FieldVault.Lookup lookup = vault.primaryKeys(typeId, keys);
        jdbc.query("""
                SELECT primary_key, id FROM ontology_objects
                 WHERE object_type_id = ? AND deleted_at IS NULL AND primary_key = ANY(?)
                """, rs -> { found.put(lookup.original(rs.getString(1)), rs.getObject(2, UUID.class)); }, typeId, lookup.stored());
        return found;
    }

    /** Active objects that share at least one blocking key with the given ones. */
    public List<OntologyObject> candidates(UUID typeId, UUID except, Collection<String> blockingKeys, int limit) {
        if (blockingKeys.isEmpty()) return List.of();
        return jdbc.query(SELECT + FROM + """
                WHERE o.deleted_at IS NULL AND o.id IN (SELECT system_objects_sharing_key(?, ?::text[], ?, ?))
                """, row(), typeId, vault.blockingKeys(typeId, blockingKeys).stored(), except, limit);
    }

    /** Active objects of the same type that lead, over links of this type, to the same object as the given one. */
    public List<OntologyObject> sharingLink(OntologyObject object, LinkDefinition link, int limit) {
        boolean outgoing = link.sourceTypeId().equals(object.getObjectTypeId());
        String own = outgoing ? "source_id" : "target_id", other = outgoing ? "target_id" : "source_id";
        return jdbc.query(SELECT + FROM + " WHERE o.deleted_at IS NULL AND o.id IN (SELECT b." + own + " FROM object_links a JOIN object_links b ON b.link_type_id = a.link_type_id AND b."
                + other + " = a." + other + " WHERE a.link_type_id = ? AND a." + own + " = ? AND b." + own + " <> ?) LIMIT ?", row(), link.id(), object.getId(), object.getId(), limit);
    }

    RowMapper<OntologyObject> row() {
        return (rs, i) -> OntologyObject.builder()
                .id(rs.getObject("id", UUID.class))
                .objectTypeId(rs.getObject("object_type_id", UUID.class))
                .objectTypeName(rs.getString("type_name"))
                .properties(vault.read(rs.getString("properties")))
                .version(rs.getLong("version"))
                .schemaVersion(rs.getInt("schema_version"))
                .createdAt(rs.getObject("created_at", OffsetDateTime.class).toInstant())
                .updatedAt(rs.getObject("updated_at", OffsetDateTime.class).toInstant())
                .build();
    }
}
