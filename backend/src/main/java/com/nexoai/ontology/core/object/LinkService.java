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
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Creates and removes links. Link type, object types and cardinality are checked, changes are recorded. */
@Service
@RequiredArgsConstructor
@Transactional
public class LinkService {

    public record Link(UUID id, String linkType, UUID sourceId, UUID targetId) {}

    /** A link by the id its target has at a source. */
    public record ExternalTarget(UUID dataSourceId, String externalId) {}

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
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO object_links (id, link_type_id, source_id, target_id) VALUES (?, ?, ?, ?)",
                id, type.id(), sourceId, targetId);
        recorder.links(List.of(new LinkChange(id, type.name(), sourceId, type.sourceType(), targetId, true)),
                source, Instant.now());
        return new Link(id, type.name(), sourceId, targetId);
    }

    /**
     * Makes {@code targets} the only links of this type from {@code sourceId}, as a source describes
     * them. A target that has not arrived yet is remembered and linked when it does.
     */
    public void replace(LinkDefinition type, UUID sourceId, List<ExternalTarget> targets, ChangeSource source) {
        Map<UUID, UUID> current = new HashMap<>();   // target -> link
        jdbc.query("SELECT id, target_id FROM object_links WHERE link_type_id = ? AND source_id = ?",
                rs -> { current.put(rs.getObject(2, UUID.class), rs.getObject(1, UUID.class)); }, type.id(), sourceId);
        jdbc.update("DELETE FROM pending_links WHERE link_type_id = ? AND source_id = ?", type.id(), sourceId);
        List<UUID> resolved = new ArrayList<>();
        List<ExternalTarget> waiting = new ArrayList<>();
        for (ExternalTarget target : targets) {
            List<UUID> found = targetIds(type.targetTypeId(), target);
            if (found.isEmpty()) waiting.add(target);
            else resolved.add(found.getFirst());
        }
        current.keySet().stream().filter(target -> !resolved.contains(target))
                .forEach(target -> remove(current.get(target), source));
        resolved.stream().filter(target -> !current.containsKey(target))
                .forEach(target -> create(type.name(), sourceId, target, source));
        waiting.forEach(target -> addPending(type, sourceId, target));
    }

    /** Creates the link, or remembers it until the target arrives. Returns whether it exists now. */
    public boolean createByExternalId(LinkDefinition type, UUID sourceId, ExternalTarget target, ChangeSource source) {
        List<UUID> found = targetIds(type.targetTypeId(), target);
        if (found.isEmpty()) {
            addPending(type, sourceId, target);
            return false;
        }
        create(type.name(), sourceId, found.getFirst(), source);
        return true;
    }

    private List<UUID> targetIds(UUID typeId, ExternalTarget target) {
        return jdbc.queryForList("""
                SELECT object_id FROM object_sources
                 WHERE object_type_id = ? AND data_source_id IS NOT DISTINCT FROM ?::uuid AND external_id = ?
                """, UUID.class, typeId, target.dataSourceId(), target.externalId());
    }

    private void addPending(LinkDefinition type, UUID sourceId, ExternalTarget target) {
        jdbc.update("""
                INSERT INTO pending_links (link_type_id, source_id, target_type_id, target_source_id, target_external_id)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, type.id(), sourceId, type.targetTypeId(), target.dataSourceId(), target.externalId());
    }

    /** Creates the links that waited for these objects. A link that no longer fits stays pending. */
    void resolvePending(UUID typeId, UUID dataSourceId, Map<String, UUID> arrived, ChangeSource source) {
        if (arrived.isEmpty()) return;
        record Waiting(UUID id, String linkType, UUID sourceId, String externalId) {}
        List<Waiting> waiting = jdbc.query("""
                SELECT p.id, l.api_name, p.source_id, p.target_external_id
                  FROM pending_links p JOIN link_types l ON l.id = p.link_type_id
                 WHERE p.target_type_id = ? AND p.target_source_id IS NOT DISTINCT FROM ?::uuid
                   AND p.target_external_id = ANY(?)
                """, (rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class), rs.getString(4)), typeId, dataSourceId, arrived.keySet().toArray(String[]::new));
        for (Waiting link : waiting) {
            try {
                create(link.linkType(), link.sourceId(), arrived.get(link.externalId()), source);
                jdbc.update("DELETE FROM pending_links WHERE id = ?", link.id());
            } catch (OntologyException e) {
                // for example the cardinality; the link stays visible as pending
            }
        }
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
        jdbc.update("DELETE FROM pending_links WHERE source_id = ANY(?)", (Object) ids);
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
        jdbc.update("UPDATE pending_links SET source_id = ? WHERE source_id = ?", to, from);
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
    private void lock(LinkDefinition type, UUID sourceId, UUID targetId) {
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
