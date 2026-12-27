package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeRecorder.LinkChange;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Creates and removes links. Link type, object types and cardinality are checked, changes are recorded. */
@Service
@RequiredArgsConstructor
@Transactional
public class LinkService {

    public record Link(UUID id, String linkType, UUID sourceId, UUID targetId) {}

    /** An object by the id it has at a source; {@code dataSourceId} is null for ids chosen by callers of the API. */
    public record ExternalRef(UUID dataSourceId, String externalId) {}

    private record Ends(UUID sourceId, UUID targetId) {}

    /** What {@link #move} changed: a link kept its id and got other ends, or was dropped as a duplicate. */
    public record MovedLink(UUID id, UUID linkTypeId, UUID sourceId, UUID targetId, boolean dropped) {}

    private final SchemaCatalog schema;
    private final ChangeRecorder recorder;
    private final JdbcTemplate jdbc;

    /** Creates the link unless it exists. */
    public Link create(String linkTypeName, UUID sourceId, UUID targetId, ChangeSource source) {
        LinkDefinition type = schema.link(linkTypeName);
        requireType(sourceId, type.sourceTypeId(), type.sourceType());
        requireType(targetId, type.targetTypeId(), type.targetType());
        lock(type, sourceId, targetId);
        List<UUID> existing = jdbc.queryForList(
                "SELECT id FROM object_links WHERE link_type_id = ? AND source_id = ? AND target_id = ?",
                UUID.class, type.id(), sourceId, targetId);
        if (!existing.isEmpty()) return new Link(existing.getFirst(), type.name(), sourceId, targetId);

        if (!type.manyTargets() && exists("source_id", sourceId, type.id())) throw full(type, "source", sourceId);
        if (!type.manySources() && exists("target_id", targetId, type.id())) throw full(type, "target", targetId);
        UUID id = insert(type, new Ends(sourceId, targetId), null, source);
        return new Link(id, type.name(), sourceId, targetId);
    }

    private UUID insert(LinkDefinition type, Ends ends, UUID dataSourceId, ChangeSource source) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO object_links (id, link_type_id, source_id, target_id, data_source_id) VALUES (?, ?, ?, ?, ?)",
                id, type.id(), ends.sourceId(), ends.targetId(), dataSourceId);
        recorder.links(List.of(new LinkChange(id, type.name(), ends.sourceId(), type.sourceType(), ends.targetId(), true)),
                source, Instant.now());
        return id;
    }

    /**
     * Makes {@code wanted} the only links of this type that {@code dataSourceId} contributes to the given
     * objects. Links from elsewhere stay. An object that has not arrived yet is remembered and linked when it
     * does; a link that the cardinality does not allow is remembered as well.
     *
     * @param incoming whether the given objects are the targets of the links
     * @return number of links that wait
     */
    public int replace(LinkDefinition type, boolean incoming, Map<UUID, List<ExternalRef>> wanted, UUID dataSourceId, ChangeSource source) {
        if (wanted.isEmpty()) return 0;
        UUID[] objects = wanted.keySet().toArray(UUID[]::new);
        String own = incoming ? "target_id" : "source_id";
        Map<Ends, UUID> mine = new HashMap<>();
        Set<Ends> all = new HashSet<>();
        jdbc.query("SELECT id, source_id, target_id, data_source_id FROM object_links WHERE link_type_id = ? AND " + own + " = ANY(?)", rs -> {
            Ends ends = new Ends(rs.getObject(2, UUID.class), rs.getObject(3, UUID.class));
            all.add(ends);
            if (Objects.equals(dataSourceId, rs.getObject(4, UUID.class))) mine.put(ends, rs.getObject(1, UUID.class));
        }, type.id(), objects);
        jdbc.update("DELETE FROM pending_links WHERE link_type_id = ? AND incoming = ? AND object_id = ANY(?) AND data_source_id IS NOT DISTINCT FROM ?::uuid",
                type.id(), incoming, objects, dataSourceId);

        UUID otherType = incoming ? type.sourceTypeId() : type.targetTypeId();
        Map<ExternalRef, UUID> known = resolve(otherType, wanted.values().stream().flatMap(List::stream).collect(Collectors.toSet()));
        Set<Ends> keep = new LinkedHashSet<>();
        List<Object[]> waiting = new ArrayList<>();
        wanted.forEach((object, refs) -> refs.forEach(ref -> {
            UUID other = known.get(ref);
            if (other == null) waiting.add(pending(type, object, incoming, otherType, ref, dataSourceId));
            else keep.add(incoming ? new Ends(other, object) : new Ends(object, other));
        }));
        List<UUID> gone = mine.entrySet().stream().filter(e -> !keep.contains(e.getKey())).map(Map.Entry::getValue).toList();
        if (!gone.isEmpty()) deleteWhere("l.id = ANY(?)", source, (Object) gone.toArray(UUID[]::new));

        List<Ends> missing = keep.stream().filter(ends -> !all.contains(ends)).toList();
        Set<Ends> refused = insertAll(type, missing, dataSourceId, source);
        if (!refused.isEmpty()) {
            Map<UUID, ExternalRef> names = new HashMap<>();
            known.forEach((ref, id) -> names.put(id, ref));
            refused.forEach(ends -> waiting.add(pending(type, incoming ? ends.targetId() : ends.sourceId(), incoming, otherType,
                    names.get(incoming ? ends.sourceId() : ends.targetId()), dataSourceId)));
        }
        jdbc.batchUpdate("""
                INSERT INTO pending_links (link_type_id, object_id, incoming, other_type_id, other_source_id, other_external_id, data_source_id)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, waiting);
        return waiting.size();
    }

    /**
     * Creates links between objects that are known by reference. References that lead nowhere and links that
     * the cardinality forbids are left out.
     *
     * @return number of links that exist afterwards
     */
    public int connect(LinkDefinition type, List<Map.Entry<ExternalRef, ExternalRef>> pairs, ChangeSource source) {
        Map<ExternalRef, UUID> sources = resolve(type.sourceTypeId(), pairs.stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
        Map<ExternalRef, UUID> targets = resolve(type.targetTypeId(), pairs.stream().map(Map.Entry::getValue).collect(Collectors.toSet()));
        Set<Ends> wanted = new LinkedHashSet<>();
        for (var pair : pairs) {
            UUID from = sources.get(pair.getKey()), to = targets.get(pair.getValue());
            if (from != null && to != null) wanted.add(new Ends(from, to));
        }
        Set<Ends> existing = new HashSet<>();
        jdbc.query("SELECT source_id, target_id FROM object_links WHERE link_type_id = ? AND source_id = ANY(?)", rs -> {
            existing.add(new Ends(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
        }, type.id(), wanted.stream().map(Ends::sourceId).toArray(UUID[]::new));
        Set<Ends> refused = insertAll(type, wanted.stream().filter(ends -> !existing.contains(ends)).toList(), null, source);
        return wanted.size() - refused.size();
    }

    private static Object[] pending(LinkDefinition type, UUID object, boolean incoming, UUID otherType, ExternalRef ref, UUID dataSourceId) {
        return new Object[]{type.id(), object, incoming, otherType, ref.dataSourceId(), ref.externalId(), dataSourceId};
    }

    /** Inserts links between existing objects of the right types. Returns those that the cardinality forbids. */
    private Set<Ends> insertAll(LinkDefinition type, List<Ends> links, UUID dataSourceId, ChangeSource source) {
        if (links.isEmpty()) return Set.of();
        Set<Ends> refused = new LinkedHashSet<>();
        List<Ends> allowed = links;
        if (!type.manyTargets() || !type.manySources()) {
            // One writer at a time per link type, otherwise two could each add the only allowed link
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 1))", rs -> { }, type.id().toString());
            Set<UUID> busySources = type.manyTargets() ? null : linked("source_id", type.id(), links.stream().map(Ends::sourceId).toList());
            Set<UUID> busyTargets = type.manySources() ? null : linked("target_id", type.id(), links.stream().map(Ends::targetId).toList());
            allowed = new ArrayList<>();
            for (Ends ends : links) {
                boolean free = (busySources == null || !busySources.contains(ends.sourceId()))
                        && (busyTargets == null || !busyTargets.contains(ends.targetId()));
                if (!free) {
                    refused.add(ends);
                    continue;
                }
                if (busySources != null) busySources.add(ends.sourceId());
                if (busyTargets != null) busyTargets.add(ends.targetId());
                allowed.add(ends);
            }
        }
        List<LinkChange> changes = allowed.stream().map(ends -> new LinkChange(UUID.randomUUID(), type.name(), ends.sourceId(),
                type.sourceType(), ends.targetId(), true)).toList();
        jdbc.batchUpdate("""
                INSERT INTO object_links (id, link_type_id, source_id, target_id, data_source_id) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, changes.stream().map(c -> new Object[]{c.linkId(), type.id(), c.sourceId(), c.targetId(), dataSourceId}).toList());
        recorder.links(changes, source, Instant.now());
        return refused;
    }

    private Set<UUID> linked(String column, UUID linkTypeId, List<UUID> objects) {
        return new HashSet<>(jdbc.queryForList("SELECT DISTINCT " + column + " FROM object_links WHERE link_type_id = ? AND " + column + " = ANY(?)",
                UUID.class, linkTypeId, objects.toArray(UUID[]::new)));
    }

    /** Ids of the objects that exist, by reference. */
    private Map<ExternalRef, UUID> resolve(UUID typeId, Set<ExternalRef> refs) {
        Map<ExternalRef, UUID> known = new HashMap<>();
        Map<UUID, List<String>> bySource = new HashMap<>();
        refs.forEach(ref -> bySource.computeIfAbsent(ref.dataSourceId(), k -> new ArrayList<>()).add(ref.externalId()));
        bySource.forEach((sourceId, externalIds) -> jdbc.query("""
                SELECT external_id, object_id FROM object_sources
                 WHERE object_type_id = ? AND data_source_id IS NOT DISTINCT FROM ?::uuid AND external_id = ANY(?)
                """, rs -> { known.put(new ExternalRef(sourceId, rs.getString(1)), rs.getObject(2, UUID.class)); },
                typeId, sourceId, externalIds.toArray(String[]::new)));
        return known;
    }

    /** Creates the links that waited for these objects. A link that no longer fits stays pending. */
    void resolvePending(UUID typeId, UUID dataSourceId, Map<String, UUID> arrived, ChangeSource source) {
        if (arrived.isEmpty()) return;
        record Waiting(UUID id, String linkType, UUID object, boolean incoming, String externalId, UUID contributedBy) {}
        List<Waiting> waiting = jdbc.query("""
                SELECT p.id, l.api_name, p.object_id, p.incoming, p.other_external_id, p.data_source_id
                  FROM pending_links p JOIN link_types l ON l.id = p.link_type_id
                 WHERE p.other_type_id = ? AND p.other_source_id IS NOT DISTINCT FROM ?::uuid
                   AND p.other_external_id = ANY(?)
                """, (rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getBoolean(4),
                rs.getString(5), rs.getObject(6, UUID.class)), typeId, dataSourceId, arrived.keySet().toArray(String[]::new));
        record Group(String linkType, UUID contributedBy) {}
        Map<Group, Map<Ends, UUID>> groups = new LinkedHashMap<>();
        waiting.forEach(w -> groups.computeIfAbsent(new Group(w.linkType(), w.contributedBy()), k -> new LinkedHashMap<>())
                .put(w.incoming() ? new Ends(arrived.get(w.externalId()), w.object()) : new Ends(w.object(), arrived.get(w.externalId())), w.id()));
        groups.forEach((group, links) -> {
            Set<Ends> refused = insertAll(schema.link(group.linkType()), List.copyOf(links.keySet()), group.contributedBy(), source);
            UUID[] done = links.entrySet().stream().filter(e -> !refused.contains(e.getKey())).map(Map.Entry::getValue).toArray(UUID[]::new);
            jdbc.update("DELETE FROM pending_links WHERE id = ANY(?)", (Object) done);
        });
    }

    public void delete(String linkTypeName, UUID sourceId, UUID targetId, ChangeSource source) {
        LinkDefinition type = schema.link(linkTypeName);
        List<UUID> found = jdbc.queryForList(
                "SELECT id FROM object_links WHERE link_type_id = ? AND source_id = ? AND target_id = ?",
                UUID.class, type.id(), sourceId, targetId);
        if (found.isEmpty()) throw OntologyException.notFound("Link", linkTypeName + " " + sourceId + " -> " + targetId);
        remove(found.getFirst(), source);
    }

    public void delete(UUID linkId, ChangeSource source) {
        if (!remove(linkId, source)) throw OntologyException.notFound("Link", linkId);
    }

    private boolean remove(UUID linkId, ChangeSource source) {
        return !deleteWhere("l.id = ?", source, linkId).isEmpty();
    }

    void deleteAllOf(Collection<UUID> objectIds, ChangeSource source) {
        UUID[] ids = objectIds.toArray(UUID[]::new);
        deleteWhere("l.source_id = ANY(?) OR l.target_id = ANY(?)", source, ids, ids);
        jdbc.update("DELETE FROM pending_links WHERE object_id = ANY(?)", (Object) ids);
    }

    private List<LinkChange> deleteWhere(String condition, ChangeSource source, Object... arguments) {
        List<LinkChange> removed = jdbc.query("""
                DELETE FROM object_links l USING link_types t, object_types s
                 WHERE t.id = l.link_type_id AND s.id = t.source_object_type_id AND (%s)
                RETURNING l.id, t.api_name AS link_type, l.source_id, s.api_name AS source_type, l.target_id
                """.formatted(condition), (rs, i) -> new LinkChange(rs.getObject("id", UUID.class),
                rs.getString("link_type"), rs.getObject("source_id", UUID.class), rs.getString("source_type"),
                rs.getObject("target_id", UUID.class), false), arguments);
        recorder.links(removed, source, Instant.now());
        return removed;
    }

    /** Gives all links of one object to another, for a merge. Links the other already has are dropped. */
    List<MovedLink> move(UUID from, UUID to) {
        List<MovedLink> moved = new ArrayList<>();
        moved.addAll(jdbc.query("""
                DELETE FROM object_links l
                 WHERE (l.source_id = ? AND (l.target_id = ? OR EXISTS (SELECT 1 FROM object_links k
                            WHERE k.link_type_id = l.link_type_id AND k.source_id = ? AND k.target_id = l.target_id)))
                    OR (l.target_id = ? AND (l.source_id = ? OR EXISTS (SELECT 1 FROM object_links k
                            WHERE k.link_type_id = l.link_type_id AND k.target_id = ? AND k.source_id = l.source_id)))
                RETURNING l.id, l.link_type_id, l.source_id, l.target_id
                """, (rs, i) -> moved(rs, true), from, to, to, from, to, to));
        moved.addAll(jdbc.query("SELECT id, link_type_id, source_id, target_id FROM object_links WHERE source_id = ? OR target_id = ?",
                (rs, i) -> moved(rs, false), from, from));
        jdbc.update("UPDATE object_links SET source_id = ? WHERE source_id = ?", to, from);
        jdbc.update("UPDATE object_links SET target_id = ? WHERE target_id = ?", to, from);
        jdbc.update("""
                DELETE FROM pending_links p USING pending_links q
                 WHERE p.object_id = ? AND q.object_id = ? AND q.link_type_id = p.link_type_id AND q.incoming = p.incoming
                   AND q.other_type_id = p.other_type_id AND q.other_external_id = p.other_external_id
                   AND q.other_source_id IS NOT DISTINCT FROM p.other_source_id
                """, from, to);
        jdbc.update("UPDATE pending_links SET object_id = ? WHERE object_id = ?", to, from);
        return moved;
    }

    private static MovedLink moved(java.sql.ResultSet rs, boolean dropped) throws java.sql.SQLException {
        return new MovedLink(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), dropped);
    }

    void moveBack(JsonNode moved, UUID loserId, UUID winnerId) {
        for (JsonNode link : moved) {
            UUID id = UUID.fromString(link.path("id").asString());
            UUID source = UUID.fromString(link.path("sourceId").asString());
            UUID target = UUID.fromString(link.path("targetId").asString());
            if (link.path("dropped").asBoolean()) {
                jdbc.update("""
                        INSERT INTO object_links (id, link_type_id, source_id, target_id)
                        SELECT ?, ?::uuid, s.id, t.id FROM ontology_objects s, ontology_objects t
                         WHERE s.id = ? AND t.id = ? AND s.deleted_at IS NULL AND t.deleted_at IS NULL
                        ON CONFLICT DO NOTHING
                        """, id, link.path("linkTypeId").asString(), source, target);
            } else {
                jdbc.update("UPDATE object_links SET source_id = ?, target_id = ? WHERE id = ?", source, target, id);
            }
        }
    }

    private void requireType(UUID objectId, UUID typeId, String typeName) {
        List<UUID> actual = jdbc.queryForList(
                "SELECT object_type_id FROM ontology_objects WHERE id = ? AND deleted_at IS NULL FOR SHARE", UUID.class, objectId);
        if (actual.isEmpty()) throw OntologyException.notFound("Object", objectId);
        if (!actual.getFirst().equals(typeId)) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Object " + objectId + " is not a " + typeName);
        }
    }

    /** Cardinality is checked by a query, so two requests must not check at the same time. */
    /** Excludes others that add a link to the same ends, and {@link #insertAll} for the whole type. */
    private void lock(LinkDefinition type, UUID sourceId, UUID targetId) {
        if (type.manyTargets() && type.manySources()) return;
        jdbc.query("SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 1))", rs -> { }, type.id().toString());
        if (!type.manyTargets()) lock(type.id() + ">" + sourceId);
        if (!type.manySources()) lock(type.id() + "<" + targetId);
    }

    private void lock(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, TenantContext.getTenantId() + key);
    }

    private boolean exists(String column, UUID id, UUID linkTypeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM object_links WHERE " + column + " = ? AND link_type_id = ?)",
                Boolean.class, id, linkTypeId));
    }

    private static OntologyException full(LinkDefinition type, String end, UUID id) {
        return new OntologyException(ErrorCode.CONFLICT, "Link type " + type.name() + " is " + type.cardinality()
                + "; the " + end + " " + id + " already has a link");
    }
}
