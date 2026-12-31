package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeRecorder.LinkChange;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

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
import java.util.stream.Stream;

/** Creates and removes links. Link type, object types and cardinality are checked, changes are recorded. */
@Service
@RequiredArgsConstructor
@Transactional
public class LinkService {

    public record Link(UUID id, String linkType, UUID sourceId, UUID targetId, JsonNode properties) {}

    /** An object by the id it has at a source; {@code dataSourceId} is null for ids chosen by callers of the API. */
    public record ExternalRef(UUID dataSourceId, String externalId) {}

    /** The other end of a link and what the link says. */
    public record Reference(ExternalRef object, ObjectNode properties) {
        public Reference(ExternalRef object) {
            this(object, NOTHING);
        }
    }

    /** @param waiting links whose other end has not arrived, or that the cardinality does not allow yet */
    public record Linked(int waiting, int changed) {}

    private record Ends(UUID sourceId, UUID targetId) {}

    private record Existing(UUID id, UUID dataSourceId, ObjectNode properties) {}

    private static final ObjectNode NOTHING = JsonNodeFactory.instance.objectNode();

    /** What {@link #move} changed: a link kept its id and got other ends, or was dropped as a duplicate. */
    public record MovedLink(UUID id, UUID linkTypeId, UUID sourceId, UUID targetId, boolean dropped, JsonNode properties) {}

    private final SchemaCatalog schema;
    private final ObjectStore objects;
    private final ChangeRecorder recorder;
    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    /**
     * Creates the link. If it exists, the given properties are changed.
     *
     * @param properties what the link says; null for nothing, or to leave an existing link as it is
     */
    public Link create(String linkTypeName, UUID sourceId, UUID targetId, JsonNode properties, ChangeSource source) {
        LinkDefinition type = schema.link(linkTypeName);
        requireType(sourceId, type.sourceTypeId(), type.sourceType());
        requireType(targetId, type.targetTypeId(), type.targetType());
        lock(type, sourceId, targetId);
        List<UUID> existing = jdbc.queryForList(
                "SELECT id FROM object_links WHERE link_type_id = ? AND source_id = ? AND target_id = ?",
                UUID.class, type.id(), sourceId, targetId);
        if (!existing.isEmpty()) return update(existing.getFirst(), properties == null ? NOTHING : properties, source);
        ObjectNode checked = checked(type, null, properties == null ? NOTHING : properties);

        if (!type.manyTargets() && exists("source_id", sourceId, type.id())) throw full(type, "source", sourceId);
        if (!type.manySources() && exists("target_id", targetId, type.id())) throw full(type, "target", targetId);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO object_links (id, link_type_id, source_id, target_id, properties) VALUES (?, ?, ?, ?, ?::jsonb)",
                id, type.id(), sourceId, targetId, checked.toString());
        recorder.links(List.of(new LinkChange(id, type.name(), sourceId, type.sourceType(), targetId, null, checked)), source, Instant.now());
        return new Link(id, type.name(), sourceId, targetId, checked);
    }

    @Transactional(readOnly = true)
    public Link get(UUID linkId) {
        return get(linkId, "");
    }

    /** Changes the given properties of a link; null removes one. */
    public Link update(UUID linkId, JsonNode change, ChangeSource source) {
        Link link = get(linkId, " FOR UPDATE OF l");
        LinkDefinition type = schema.link(link.linkType());
        ObjectNode changed = checked(type, (ObjectNode) link.properties(), change);
        if (changed.equals(link.properties())) return link;
        jdbc.update("UPDATE object_links SET properties = ?::jsonb WHERE id = ?", changed.toString(), linkId);
        recorder.links(List.of(new LinkChange(linkId, type.name(), link.sourceId(), type.sourceType(), link.targetId(), link.properties(), changed)),
                source, Instant.now());
        return new Link(linkId, link.linkType(), link.sourceId(), link.targetId(), changed);
    }

    private Link get(UUID linkId, String lock) {
        return jdbc.query("""
                SELECT l.id, t.api_name, l.source_id, l.target_id, l.properties FROM object_links l JOIN link_types t ON t.id = l.link_type_id
                 WHERE l.id = ?
                """ + lock, (rs, i) -> new Link(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                mapper.readTree(rs.getString(5))), linkId).stream().findFirst().orElseThrow(() -> OntologyException.notFound("Link", linkId));
    }

    private ObjectNode checked(LinkDefinition type, ObjectNode current, JsonNode change) {
        PropertyValidator.Result result = check(type, current, change);
        if (!result.valid()) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The properties do not fit the link type " + type.name(), result.violations(), null);
        }
        return result.properties();
    }

    /** Whether properties fit a link type, and the form in which they are stored. */
    public PropertyValidator.Result check(LinkDefinition type, ObjectNode current, JsonNode change) {
        PropertyValidator.Result result = PropertyValidator.apply(type.asType(), current, change, false);
        return new PropertyValidator.Result((ObjectNode) mapper.readTree(result.properties().toString()), result.unknown(), result.violations());
    }

    /**
     * Writes the links of a data source, by reference. An object that has not arrived yet is remembered and
     * linked when it does; a link that the cardinality does not allow is remembered as well.
     *
     * @param incoming whether the given objects are the targets of the links
     * @param only     makes {@code wanted} the only links of this type that the data source contributes to the
     *                 given objects. Links from elsewhere stay.
     */
    public Linked write(LinkDefinition type, boolean incoming, Map<UUID, List<Reference>> wanted, boolean only, UUID dataSourceId, ChangeSource source) {
        if (wanted.isEmpty()) return new Linked(0, 0);
        UUID[] ids = wanted.keySet().toArray(UUID[]::new);
        Map<Ends, Existing> existing = new HashMap<>();
        jdbc.query("SELECT id, source_id, target_id, data_source_id, properties FROM object_links WHERE link_type_id = ? AND "
                + (incoming ? "target_id" : "source_id") + " = ANY(?)", rs -> {
            existing.put(new Ends(rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)),
                    new Existing(rs.getObject(1, UUID.class), rs.getObject(4, UUID.class), (ObjectNode) mapper.readTree(rs.getString(5))));
        }, type.id(), ids);
        if (only) {
            jdbc.update("DELETE FROM pending_links WHERE link_type_id = ? AND incoming = ? AND object_id = ANY(?) AND data_source_id IS NOT DISTINCT FROM ?::uuid",
                    type.id(), incoming, ids, dataSourceId);
        }

        UUID otherType = incoming ? type.sourceTypeId() : type.targetTypeId();
        FieldVault.Sealer sealer = vault.sealer(otherType);
        Map<ExternalRef, UUID> known = resolve(otherType, wanted.values().stream().flatMap(List::stream).map(Reference::object).collect(Collectors.toSet()));
        Map<Ends, ObjectNode> keep = new LinkedHashMap<>();
        List<Object[]> waiting = new ArrayList<>();
        wanted.forEach((object, references) -> references.forEach(r -> {
            UUID other = known.get(r.object());
            if (other == null) waiting.add(pending(sealer, type, object, incoming, otherType, r, dataSourceId));
            else keep.put(incoming ? new Ends(other, object) : new Ends(object, other), r.properties());
        }));
        if (only) {
            UUID[] gone = existing.entrySet().stream().filter(e -> Objects.equals(dataSourceId, e.getValue().dataSourceId()) && !keep.containsKey(e.getKey()))
                    .map(e -> e.getValue().id()).toArray(UUID[]::new);
            if (gone.length > 0) deleteWhere("l.id = ANY(?)", source, (Object) gone);
        }
        Map<Ends, ObjectNode> missing = new LinkedHashMap<>();
        List<LinkChange> changed = new ArrayList<>();
        keep.forEach((ends, properties) -> {
            Existing link = existing.get(ends);
            if (link == null) {
                missing.put(ends, properties);
                return;
            }
            // Another source, or a person, can have said something else about the link; that stays
            ObjectNode merged = Objects.equals(dataSourceId, link.dataSourceId()) ? properties : link.properties().deepCopy();
            if (merged != properties) properties.properties().forEach(e -> merged.set(e.getKey(), e.getValue()));
            if (!merged.equals(link.properties())) changed.add(new LinkChange(link.id(), type.name(), ends.sourceId(), type.sourceType(), ends.targetId(), link.properties(), merged));
        });
        jdbc.batchUpdate("UPDATE object_links SET properties = ?::jsonb WHERE id = ?", changed.stream().map(c -> new Object[]{c.after().toString(), c.linkId()}).toList());
        recorder.links(changed, source, Instant.now());
        Set<Ends> refused = insertAll(type, missing, dataSourceId, source);
        if (!refused.isEmpty()) {
            Map<UUID, ExternalRef> names = new HashMap<>();
            known.forEach((ref, id) -> names.put(id, ref));
            refused.forEach(ends -> waiting.add(pending(sealer, type, incoming ? ends.targetId() : ends.sourceId(), incoming, otherType,
                    new Reference(names.get(incoming ? ends.sourceId() : ends.targetId()), missing.get(ends)), dataSourceId)));
        }
        jdbc.batchUpdate("""
                INSERT INTO pending_links (link_type_id, object_id, incoming, other_type_id, other_source_id, other_external_id, other_external_ref, data_source_id, properties)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (link_type_id, object_id, incoming, other_type_id, other_source_id, other_external_id) DO UPDATE SET properties = EXCLUDED.properties
                """, waiting);
        return new Linked(waiting.size(), changed.size() + missing.size() - refused.size());
    }

    /**
     * Creates links between objects that are known by reference. References that lead nowhere and links that
     * the cardinality forbids are left out.
     *
     * @return number of links that exist afterwards
     */
    public int connect(LinkDefinition type, List<Pair> pairs, ChangeSource source) {
        Map<ExternalRef, UUID> sources = resolve(type.sourceTypeId(), pairs.stream().map(Pair::source).collect(Collectors.toSet()));
        Map<ExternalRef, UUID> targets = resolve(type.targetTypeId(), pairs.stream().map(Pair::target).collect(Collectors.toSet()));
        Map<Ends, ObjectNode> wanted = new LinkedHashMap<>();
        for (Pair pair : pairs) {
            UUID from = sources.get(pair.source()), to = targets.get(pair.target());
            PropertyValidator.Result properties = check(type, null, pair.properties());
            if (from != null && to != null && properties.valid()) wanted.put(new Ends(from, to), properties.properties());
        }
        Set<Ends> existing = new HashSet<>();
        jdbc.query("SELECT source_id, target_id FROM object_links WHERE link_type_id = ? AND source_id = ANY(?)", rs -> {
            existing.add(new Ends(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
        }, type.id(), wanted.keySet().stream().map(Ends::sourceId).toArray(UUID[]::new));
        Map<Ends, ObjectNode> missing = new LinkedHashMap<>(wanted);
        missing.keySet().removeAll(existing);
        return wanted.size() - insertAll(type, missing, null, source).size();
    }

    public record Pair(ExternalRef source, ExternalRef target, JsonNode properties) {}

    private static Object[] pending(FieldVault.Sealer sealer, LinkDefinition type, UUID object, boolean incoming, UUID otherType, Reference other, UUID dataSourceId) {
        String externalId = other.object().externalId();
        return new Object[]{type.id(), object, incoming, otherType, other.object().dataSourceId(), sealer.externalId(externalId), sealer.externalRef(externalId), dataSourceId,
                other.properties().toString()};
    }

    /** Inserts links between existing objects of the right types. Returns those that the cardinality forbids, or that lost an end. */
    private Set<Ends> insertAll(LinkDefinition type, Map<Ends, ObjectNode> wanted, UUID dataSourceId, ChangeSource source) {
        if (wanted.isEmpty()) return Set.of();
        Map<UUID, UUID> now = objects.hold(wanted.keySet().stream().flatMap(e -> Stream.of(e.sourceId(), e.targetId())).collect(Collectors.toSet()));
        Set<Ends> refused = new LinkedHashSet<>();
        Map<Ends, ObjectNode> links = new LinkedHashMap<>();
        Map<Ends, Ends> asked = new HashMap<>();
        wanted.forEach((ends, properties) -> {
            Ends held = new Ends(now.get(ends.sourceId()), now.get(ends.targetId()));
            if (held.sourceId() == null || held.targetId() == null) {
                refused.add(ends);
                return;
            }
            // The two are one object now, and a merge keeps no link from an object to itself
            if (held.sourceId().equals(held.targetId()) && !ends.sourceId().equals(ends.targetId())) return;
            links.put(held, properties);
            asked.put(held, ends);
        });
        Collection<Ends> allowed = links.keySet();
        if (!type.manyTargets() || !type.manySources()) {
            // One writer at a time per link type, otherwise two could each add the only allowed link
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 1))", rs -> { }, type.id().toString());
            Set<UUID> busySources = type.manyTargets() ? null : linked("source_id", type.id(), links.keySet().stream().map(Ends::sourceId).toList());
            Set<UUID> busyTargets = type.manySources() ? null : linked("target_id", type.id(), links.keySet().stream().map(Ends::targetId).toList());
            allowed = new ArrayList<>();
            for (Ends ends : links.keySet()) {
                boolean free = (busySources == null || !busySources.contains(ends.sourceId()))
                        && (busyTargets == null || !busyTargets.contains(ends.targetId()));
                if (!free) {
                    refused.add(asked.get(ends));
                    continue;
                }
                if (busySources != null) busySources.add(ends.sourceId());
                if (busyTargets != null) busyTargets.add(ends.targetId());
                allowed.add(ends);
            }
        }
        List<LinkChange> changes = allowed.stream().map(ends -> new LinkChange(UUID.randomUUID(), type.name(), ends.sourceId(),
                type.sourceType(), ends.targetId(), null, links.get(ends))).toList();
        jdbc.batchUpdate("""
                INSERT INTO object_links (id, link_type_id, source_id, target_id, data_source_id, properties) VALUES (?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT DO NOTHING
                """, changes.stream().map(c -> new Object[]{c.linkId(), type.id(), c.sourceId(), c.targetId(), dataSourceId, c.after().toString()}).toList());
        recorder.links(changes, source, Instant.now());
        return refused;
    }

    private Set<UUID> linked(String column, UUID linkTypeId, List<UUID> objects) {
        return new HashSet<>(jdbc.queryForList("SELECT DISTINCT " + column + " FROM object_links WHERE link_type_id = ? AND " + column + " = ANY(?)",
                UUID.class, linkTypeId, objects.toArray(UUID[]::new)));
    }

    /** Ids of the objects that exist, by reference. */
    @Transactional(readOnly = true)
    public Map<ExternalRef, UUID> find(UUID typeId, Set<ExternalRef> refs) {
        return resolve(typeId, refs);
    }

    private Map<ExternalRef, UUID> resolve(UUID typeId, Set<ExternalRef> refs) {
        Map<ExternalRef, UUID> known = new HashMap<>();
        Map<UUID, List<String>> bySource = new HashMap<>();
        refs.forEach(ref -> bySource.computeIfAbsent(ref.dataSourceId(), k -> new ArrayList<>()).add(ref.externalId()));
        bySource.forEach((sourceId, externalIds) -> {
            FieldVault.Lookup lookup = vault.externalIds(typeId, externalIds);
            jdbc.query("""
                    SELECT external_id, object_id FROM object_sources
                     WHERE object_type_id = ? AND data_source_id IS NOT DISTINCT FROM ?::uuid AND external_id = ANY(?)
                    """, rs -> { known.put(new ExternalRef(sourceId, lookup.original(rs.getString(1))), rs.getObject(2, UUID.class)); },
                    typeId, sourceId, lookup.stored());
        });
        return known;
    }

    /** Creates the links that waited for these objects. A link that no longer fits stays pending. */
    void resolvePending(UUID typeId, UUID dataSourceId, Map<String, UUID> arrived, ChangeSource source) {
        if (arrived.isEmpty()) return;
        FieldVault.Lookup lookup = vault.externalIds(typeId, arrived.keySet());
        record Waiting(UUID id, String linkType, UUID object, boolean incoming, String externalId, UUID contributedBy, ObjectNode properties) {}
        List<Waiting> waiting = jdbc.query("""
                SELECT p.id, l.api_name, p.object_id, p.incoming, p.other_external_id, p.data_source_id, p.properties
                  FROM pending_links p JOIN link_types l ON l.id = p.link_type_id
                 WHERE p.other_type_id = ? AND p.other_source_id IS NOT DISTINCT FROM ?::uuid
                   AND p.other_external_id = ANY(?)
                """, (rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getBoolean(4),
                lookup.original(rs.getString(5)), rs.getObject(6, UUID.class), (ObjectNode) mapper.readTree(rs.getString(7))), typeId, dataSourceId, lookup.stored());
        record Group(String linkType, UUID contributedBy) {}
        Map<Group, Map<Ends, Waiting>> groups = new LinkedHashMap<>();
        waiting.forEach(w -> groups.computeIfAbsent(new Group(w.linkType(), w.contributedBy()), k -> new LinkedHashMap<>())
                .put(w.incoming() ? new Ends(arrived.get(w.externalId()), w.object()) : new Ends(w.object(), arrived.get(w.externalId())), w));
        groups.forEach((group, links) -> {
            Map<Ends, ObjectNode> found = new LinkedHashMap<>();
            links.forEach((ends, w) -> found.put(ends, w.properties()));
            Set<Ends> refused = insertAll(schema.link(group.linkType()), found, group.contributedBy(), source);
            UUID[] done = links.entrySet().stream().filter(e -> !refused.contains(e.getKey())).map(e -> e.getValue().id()).toArray(UUID[]::new);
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

    /** Removes links that a source delivered, at most {@code limit}. Returns how many. */
    public int deleteFromSource(UUID dataSourceId, int limit, ChangeSource source) {
        jdbc.update("DELETE FROM pending_links WHERE data_source_id = ? OR other_source_id = ?", dataSourceId, dataSourceId);
        return deleteWhere("l.id IN (SELECT id FROM object_links WHERE data_source_id = ? LIMIT ?)", source, dataSourceId, limit).size();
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
                RETURNING l.id, t.api_name AS link_type, l.source_id, s.api_name AS source_type, l.target_id, l.properties
                """.formatted(condition), (rs, i) -> new LinkChange(rs.getObject("id", UUID.class),
                rs.getString("link_type"), rs.getObject("source_id", UUID.class), rs.getString("source_type"),
                rs.getObject("target_id", UUID.class), mapper.readTree(rs.getString("properties")), null), arguments);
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
                RETURNING l.id, l.link_type_id, l.source_id, l.target_id, l.properties
                """, (rs, i) -> moved(rs, true), from, to, to, from, to, to));
        moved.addAll(jdbc.query("SELECT id, link_type_id, source_id, target_id, properties FROM object_links WHERE source_id = ? OR target_id = ?",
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

    private MovedLink moved(java.sql.ResultSet rs, boolean dropped) throws java.sql.SQLException {
        return new MovedLink(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), dropped, dropped ? mapper.readTree(rs.getString(5)) : null);
    }

    void moveBack(JsonNode moved, UUID loserId, UUID winnerId) {
        for (JsonNode link : moved) {
            UUID id = UUID.fromString(link.path("id").asString());
            UUID source = UUID.fromString(link.path("sourceId").asString());
            UUID target = UUID.fromString(link.path("targetId").asString());
            if (link.path("dropped").asBoolean()) {
                jdbc.update("""
                        INSERT INTO object_links (id, link_type_id, properties, source_id, target_id)
                        SELECT ?, ?::uuid, ?::jsonb, s.id, t.id FROM ontology_objects s, ontology_objects t
                         WHERE s.id = ? AND t.id = ? AND s.deleted_at IS NULL AND t.deleted_at IS NULL
                        ON CONFLICT DO NOTHING
                        """, id, link.path("linkTypeId").asString(), link.path("properties").isObject() ? link.path("properties").toString() : "{}", source, target);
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
