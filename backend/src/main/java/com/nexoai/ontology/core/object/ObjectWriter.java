package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.entityresolution.BlockingKeys;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.ml.EmbeddingService;
import com.nexoai.ontology.core.object.ChangeRecorder.Change;
import com.nexoai.ontology.core.object.ChangeRecorder.Operation;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The only way objects are changed. Every change is validated against the object type, gets a new
 * version, and leaves history, lineage, audit and usage records in the same transaction
 * ({@link ChangeRecorder}). Embedding and duplicate detection follow as jobs.
 *
 * Changes are partial: properties that are not mentioned stay, and null removes a property.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class ObjectWriter {

    public static final String EMBED_JOB = "EMBED";
    public static final String RESOLVE_JOB = "RESOLVE";

    /** One record of a source, identified by its id there. */
    public record SourceRecord(String externalId, JsonNode properties) {}

    /** {@code index} is the position in the batch. */
    public record Rejection(int index, String externalId, List<Violation> reasons) {}

    /** {@code ids} has one entry per record; null for rejected ones. */
    public record UpsertResult(int created, int updated, int unchanged, List<UUID> ids, List<Rejection> rejected) {}

    private record SourceRow(UUID id, UUID objectId, JsonNode properties, boolean suppressed) {}

    private final SchemaCatalog schema;
    private final ObjectStore store;
    private final ChangeRecorder recorder;
    private final LinkService links;
    private final PlanLimits limits;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OntologyObject create(String typeName, JsonNode properties, ChangeSource source) {
        TypeDefinition type = schema.type(typeName);
        PropertyValidator.Result result = checked(type, null, properties);
        String key = primaryKey(type, result.properties());
        if (key != null && !store.byPrimaryKeys(type.id(), List.of(key)).isEmpty()) throw duplicateKey(type, key);
        limits.checkObjects(1);
        Instant now = now();
        OntologyObject created = newObject(type, result.properties(), now);
        persist(type, List.of(new Change(Operation.CREATE, null, created)), source, now);
        quarantine(type, created.getId(), result.unknown());
        return created;
    }

    /**
     * @param expectedVersion the version the change is based on, or null to change whatever is there
     */
    public OntologyObject update(UUID id, JsonNode change, Long expectedVersion, ChangeSource source) {
        OntologyObject current = store.getForUpdate(id);
        checkVersion(current, expectedVersion);
        TypeDefinition type = schema.type(current.getObjectTypeId());
        PropertyValidator.Result result = checked(type, (ObjectNode) current.getProperties(), change);
        quarantine(type, id, result.unknown());
        if (result.properties().equals(current.getProperties())) return current;
        String key = primaryKey(type, result.properties());
        if (key != null) {
            UUID holder = store.byPrimaryKeys(type.id(), List.of(key)).get(key);
            if (holder != null && !holder.equals(current.getId())) throw duplicateKey(type, key);
        }
        Instant now = now();
        OntologyObject updated = nextVersion(type, current, result.properties(), now);
        persist(type, List.of(new Change(Operation.UPDATE, current, updated)), source, now);
        return updated;
    }

    /** Marks the object as deleted and removes its links. The data stays until it is erased. */
    public void delete(UUID id, Long expectedVersion, ChangeSource source) {
        OntologyObject current = store.getForUpdate(id);
        checkVersion(current, expectedVersion);
        delete(List.of(current), source);
    }

    /** Records that a source still has, although they could not be written. */
    public void markPresent(UUID dataSourceId, UUID typeId, Collection<String> externalIds, UUID run) {
        jdbc.update("""
                UPDATE object_sources SET last_seen_at = now(), last_seen_run = ?
                 WHERE object_type_id = ? AND data_source_id = ? AND external_id = ANY(?)
                """, run, typeId, dataSourceId, externalIds.toArray(String[]::new));
    }

    /**
     * Deletes the objects of a type that a full load did not contain.
     *
     * @param startedAt of the load; records that arrived since then in another way are kept
     */
    public int deleteMissing(UUID dataSourceId, UUID typeId, UUID run, Instant startedAt, int limit, ChangeSource source) {
        return withdraw(jdbc.queryForList("""
                DELETE FROM object_sources WHERE id IN (
                    SELECT id FROM object_sources WHERE data_source_id = ? AND object_type_id = ?
                       AND last_seen_run IS DISTINCT FROM ? AND last_seen_at < ? LIMIT ?)
                RETURNING object_id
                """, UUID.class, dataSourceId, typeId, run, startedAt.atOffset(ZoneOffset.UTC), limit), source);
    }

    /** Deletes an object because its source did. */
    public boolean deleteFromSource(UUID dataSourceId, UUID typeId, String externalId, ChangeSource source) {
        return withdraw(jdbc.queryForList("""
                DELETE FROM object_sources WHERE data_source_id = ? AND object_type_id = ? AND external_id = ? RETURNING object_id
                """, UUID.class, dataSourceId, typeId, externalId), source) > 0;
    }

    /** An object with another source stays; only the record of this source goes. */
    private int withdraw(List<UUID> objects, ChangeSource source) {
        if (objects.isEmpty()) return 0;
        Set<UUID> kept = new HashSet<>(jdbc.queryForList("SELECT DISTINCT object_id FROM object_sources WHERE object_id = ANY(?)",
                UUID.class, (Object) objects.toArray(UUID[]::new)));
        delete(store.byIdsForUpdate(objects.stream().filter(id -> !kept.contains(id)).toList()).values(), source);
        return objects.size();
    }

    private void delete(Collection<OntologyObject> objects, ChangeSource source) {
        if (objects.isEmpty()) return;
        UUID[] ids = objects.stream().map(OntologyObject::getId).toArray(UUID[]::new);
        links.deleteAllOf(List.of(ids), source);
        jdbc.update("DELETE FROM object_sources WHERE object_id = ANY(?)", (Object) ids);
        Instant now = now();
        jdbc.update("UPDATE ontology_objects SET deleted_at = ?, updated_at = ?, version = version + 1 WHERE id = ANY(?)",
                now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), ids);
        recorder.objects(objects.stream().map(o -> new Change(Operation.DELETE, o, null)).toList(), source, now);
    }

    /** Creates or updates one object by its id at a source. */
    public OntologyObject upsert(String typeName, UUID dataSourceId, SourceRecord record, ChangeSource source) {
        UpsertResult result = upsertAll(schema.type(typeName), dataSourceId, List.of(record), null, false, source);
        if (!result.rejected().isEmpty()) throw invalid(typeName, result.rejected().getFirst().reasons());
        return store.get(result.ids().getFirst());
    }

    /**
     * Creates or updates objects by their ids at a source. Records that do not fit are skipped and
     * returned with the reasons; a record equal to the previous one from this source changes nothing.
     *
     * @param dataSourceId null for ids that callers of the API chose
     * @param run          identifies a full load, for {@link #deleteMissing}; may be null
     * @param lenient      see {@link PropertyValidator#apply}
     */
    public UpsertResult upsertAll(TypeDefinition type, UUID dataSourceId, List<SourceRecord> records, UUID run,
                                  boolean lenient, ChangeSource source) {
        // Two loads of the same source would otherwise both create an object for a new id
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { },
                TenantContext.getTenantId() + "/" + type.id() + "/" + dataSourceId);
        Instant now = now();
        Map<String, SourceRow> known = sourceRows(type.id(), dataSourceId, records);
        Map<UUID, OntologyObject> objects = store.byIdsForUpdate(known.values().stream().map(SourceRow::objectId).toList());
        Map<UUID, List<PriorityRow>> others = higherPriority(objects.keySet(), dataSourceId);

        UUID[] ids = new UUID[records.size()];
        List<Rejection> rejected = new ArrayList<>();
        List<Change> changes = new ArrayList<>();
        Map<Integer, String> keys = new LinkedHashMap<>();       // record index -> primary key
        Map<Integer, Change> changeOf = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        List<Object[]> newSources = new ArrayList<>(), changedSources = new ArrayList<>();
        List<UUID> seenSources = new ArrayList<>();
        Map<UUID, Integer> changedIn = new HashMap<>();
        Map<Integer, ObjectNode> unknown = new LinkedHashMap<>();

        for (int i = 0; i < records.size(); i++) {
            SourceRecord record = records.get(i);
            if (record.externalId() == null || record.externalId().isBlank() || record.externalId().length() > 500) {
                rejected.add(new Rejection(i, record.externalId(),
                        List.of(new Violation("externalId", "is required and can have up to 500 characters"))));
                continue;
            }
            if (!seen.add(record.externalId())) {
                rejected.add(new Rejection(i, record.externalId(),
                        List.of(new Violation("externalId", "occurs more than once in this batch"))));
                continue;
            }
            SourceRow row = known.get(record.externalId());
            OntologyObject current = row == null ? null : objects.get(row.objectId());
            if (row != null) seenSources.add(row.id());
            if (!record.properties().isObject()) {
                rejected.add(new Rejection(i, record.externalId(),
                        List.of(new Violation("properties", "has to be a JSON object"))));
                continue;
            }
            JsonNode state = canonical(record.properties());
            if (current != null && (row.suppressed() || state.equals(row.properties()))) {
                ids[i] = current.getId();
                continue;
            }
            JsonNode change = current == null ? state
                    : withoutOverridden(difference(row.properties(), state), others.get(current.getId()));
            PropertyValidator.Result result = apply(type,
                    current == null ? null : (ObjectNode) current.getProperties(), change, lenient);
            if (!result.valid()) {
                rejected.add(new Rejection(i, record.externalId(), result.violations()));
                continue;
            }
            if (current == null) {
                OntologyObject created = newObject(type, result.properties(), now);
                changeOf.put(i, new Change(Operation.CREATE, null, created));
                ids[i] = created.getId();
                newSources.add(new Object[]{created.getId(), type.id(), dataSourceId, record.externalId(),
                        state.toString(), run});
            } else {
                ids[i] = current.getId();
                changedSources.add(new Object[]{state.toString(), row.id()});
                if (!result.properties().equals(current.getProperties())) {
                    // Several records can lead to one object after a merge; they make one change
                    Integer earlier = changedIn.put(current.getId(), i);
                    OntologyObject base = earlier == null ? current : changeOf.remove(earlier).before();
                    OntologyObject updated = nextVersion(type, base, result.properties(), now);
                    changeOf.put(i, new Change(Operation.UPDATE, base, updated));
                    objects.put(current.getId(), updated);
                }
            }
            String key = primaryKey(type, result.properties());
            if (key != null && changeOf.containsKey(i)) keys.put(i, key);
            if (!result.unknown().isEmpty()) unknown.put(i, result.unknown());
        }

        rejectDuplicateKeys(type, records, keys, changeOf, ids, rejected, newSources);
        changes.addAll(changeOf.values());
        int created = (int) changes.stream().filter(c -> c.operation() == Operation.CREATE).count();
        if (created > 0) limits.checkObjects(created);
        persist(type, changes, source, now);
        jdbc.batchUpdate("""
                INSERT INTO object_sources (object_id, object_type_id, data_source_id, external_id, properties, last_seen_run)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                """, newSources);
        jdbc.batchUpdate("UPDATE object_sources SET properties = ?::jsonb WHERE id = ?", changedSources);
        jdbc.update("UPDATE object_sources SET last_seen_at = now(), last_seen_run = ? WHERE id = ANY(?)",
                run, seenSources.toArray(UUID[]::new));
        unknown.forEach((index, extra) -> {
            if (ids[index] != null) quarantine(type, ids[index], extra);
        });
        links.resolvePending(type.id(), dataSourceId, newExternalIds(newSources), source);

        List<UUID> result = Arrays.asList(ids);
        int written = changes.size();
        int unchanged = records.size() - rejected.size() - written;
        return new UpsertResult(created, written - created, unchanged, result, rejected);
    }

    /** What changed at the source, so that edits made here survive until the source changes the same property. */
    private JsonNode difference(JsonNode before, JsonNode after) {
        ObjectNode change = mapper.createObjectNode();
        after.properties().forEach(e -> {
            if (!e.getValue().equals(before.get(e.getKey()))) change.set(e.getKey(), e.getValue());
        });
        before.propertyNames().forEach(name -> {
            if (!after.has(name)) change.putNull(name);
        });
        return change;
    }

    private static Map<String, UUID> newExternalIds(List<Object[]> newSources) {
        Map<String, UUID> ids = new LinkedHashMap<>();
        newSources.forEach(row -> ids.put((String) row[3], (UUID) row[0]));
        return ids;
    }

    /** A primary key can exist once per type. The record that would add it a second time is refused. */
    private void rejectDuplicateKeys(TypeDefinition type, List<SourceRecord> records, Map<Integer, String> keys,
                                     Map<Integer, Change> changeOf, UUID[] ids, List<Rejection> rejected,
                                     List<Object[]> newSources) {
        if (keys.isEmpty()) return;
        Map<String, UUID> holders = new HashMap<>(store.byPrimaryKeys(type.id(), new HashSet<>(keys.values())));
        keys.forEach((index, key) -> {
            UUID holder = holders.putIfAbsent(key, ids[index]);
            if (holder == null || holder.equals(ids[index])) return;
            String property = type.primaryKey().orElseThrow().name();
            rejected.add(new Rejection(index, records.get(index).externalId(),
                    List.of(new Violation(property, "'" + key + "' already belongs to another " + type.name()))));
            UUID refused = ids[index];
            newSources.removeIf(row -> row[0].equals(refused));
            changeOf.remove(index);
            ids[index] = null;
        });
    }

    private Map<String, SourceRow> sourceRows(UUID typeId, UUID dataSourceId, List<SourceRecord> records) {
        Map<String, SourceRow> rows = new HashMap<>();
        jdbc.query("""
                SELECT id, object_id, external_id, properties, suppressed FROM object_sources
                 WHERE object_type_id = ? AND data_source_id IS NOT DISTINCT FROM ?::uuid AND external_id = ANY(?)
                """, rs -> {
            rows.put(rs.getString("external_id"), new SourceRow(rs.getObject("id", UUID.class),
                    rs.getObject("object_id", UUID.class), mapper.readTree(rs.getString("properties")),
                    rs.getBoolean("suppressed")));
        }, typeId, dataSourceId, records.stream().map(SourceRecord::externalId).toArray(String[]::new));
        return rows;
    }

    private record PriorityRow(JsonNode properties) {}

    /** Records of other sources that win over {@code dataSourceId} where both have a value. */
    private Map<UUID, List<PriorityRow>> higherPriority(Collection<UUID> objectIds, UUID dataSourceId) {
        Map<UUID, List<PriorityRow>> rows = new HashMap<>();
        if (objectIds.isEmpty() || dataSourceId == null) return rows;
        jdbc.query("""
                SELECT s.object_id, s.properties FROM object_sources s
                  JOIN data_source_definitions other ON other.id = s.data_source_id
                  JOIN data_source_definitions own ON own.id = ?
                 WHERE s.object_id = ANY(?) AND other.priority < own.priority
                """, rs -> {
            rows.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                    .add(new PriorityRow(mapper.readTree(rs.getString(2))));
        }, dataSourceId, objectIds.toArray(UUID[]::new));
        return rows;
    }

    private static JsonNode withoutOverridden(JsonNode properties, List<PriorityRow> others) {
        if (others == null || !properties.isObject()) return properties;
        ObjectNode remaining = ((ObjectNode) properties).deepCopy();
        others.forEach(o -> o.properties().properties().forEach(e -> {
            if (!e.getValue().isNull()) remaining.remove(e.getKey());
        }));
        return remaining;
    }

    /**
     * Merges {@code loserId} into {@code winnerId}: the winner keeps its values and takes over what it
     * lacks, along with links, source records and comments. The id of the loser leads to the winner.
     *
     * @return what was moved, for {@link #unmerge}
     */
    public ObjectNode merge(UUID winnerId, UUID loserId, ChangeSource source) {
        Map<UUID, OntologyObject> both = store.byIdsForUpdate(List.of(winnerId, loserId));
        OntologyObject winner = Optional.ofNullable(both.get(winnerId))
                .orElseThrow(() -> OntologyException.notFound("Object", winnerId));
        OntologyObject loser = Optional.ofNullable(both.get(loserId))
                .orElseThrow(() -> OntologyException.notFound("Object", loserId));
        if (!winner.getObjectTypeId().equals(loser.getObjectTypeId())) {
            throw new OntologyException(ErrorCode.CONFLICT, "Objects of different types cannot be merged");
        }
        TypeDefinition type = schema.type(winner.getObjectTypeId());
        ObjectNode moved = mapper.createObjectNode();
        moved.set("winnerProperties", winner.getProperties());
        moved.set("links", mapper.valueToTree(links.move(loserId, winnerId)));
        moved.set("sources", mapper.valueToTree(jdbc.queryForList(
                "UPDATE object_sources SET object_id = ? WHERE object_id = ? RETURNING id", UUID.class, winnerId, loserId)));
        moved.set("comments", mapper.valueToTree(jdbc.queryForList(
                "UPDATE object_comments SET object_id = ? WHERE object_id = ? RETURNING id", UUID.class, winnerId, loserId)));

        Instant now = now();
        jdbc.update("""
                UPDATE ontology_objects SET deleted_at = ?, merged_into = ?, merged_at = ?, merged_by = ?,
                       updated_at = ?, version = version + 1 WHERE id = ?
                """, now.atOffset(ZoneOffset.UTC), winnerId, now.atOffset(ZoneOffset.UTC),
                TenantContext.getCurrentUser(), now.atOffset(ZoneOffset.UTC), loserId);
        List<Change> changes = new ArrayList<>(List.of(new Change(Operation.DELETE, loser, null)));
        ObjectNode combined = ((ObjectNode) winner.getProperties()).deepCopy();
        loser.getProperties().properties().forEach(e -> {
            if (!combined.has(e.getKey())) combined.set(e.getKey(), e.getValue());
        });
        if (!combined.equals(winner.getProperties())) {
            Change change = new Change(Operation.UPDATE, winner, nextVersion(type, winner, combined, now));
            writeRows(type, List.of(change), now);
            changes.add(change);
        }
        recorder.objects(changes, source, now);
        return moved;
    }

    /** Undoes {@link #merge}. Properties of the winner that were changed since keep their value. */
    public void unmerge(UUID winnerId, UUID loserId, JsonNode moved, ChangeSource source) {
        Instant now = now();
        int restored = jdbc.update("""
                UPDATE ontology_objects SET deleted_at = NULL, merged_into = NULL, merged_at = NULL, merged_by = NULL,
                       updated_at = ?, version = version + 1 WHERE id = ? AND merged_into = ?
                """, now.atOffset(ZoneOffset.UTC), loserId, winnerId);
        if (restored == 0) throw new OntologyException(ErrorCode.CONFLICT, "The objects are not merged");
        links.moveBack(moved.path("links"), loserId, winnerId);
        moveBack("object_sources", moved.path("sources"), loserId);
        moveBack("object_comments", moved.path("comments"), loserId);

        OntologyObject loser = store.get(loserId);
        List<Change> changes = new ArrayList<>(List.of(new Change(Operation.RESTORE, null, loser)));
        OntologyObject winner = store.getForUpdate(winnerId);
        ObjectNode original = ((ObjectNode) winner.getProperties()).deepCopy();
        loser.getProperties().properties().forEach(e -> {
            boolean taken = !moved.path("winnerProperties").has(e.getKey());
            if (taken && e.getValue().equals(original.get(e.getKey()))) original.remove(e.getKey());
        });
        if (!original.equals(winner.getProperties())) {
            TypeDefinition type = schema.type(winner.getObjectTypeId());
            Change change = new Change(Operation.UPDATE, winner, nextVersion(type, winner, original, now));
            writeRows(type, List.of(change), now);
            changes.add(change);
        }
        recorder.objects(changes, source, now);
    }

    private void moveBack(String table, JsonNode ids, UUID objectId) {
        jdbc.batchUpdate("UPDATE " + table + " SET object_id = ? WHERE id = ?::uuid",
                ids.valueStream().map(id -> new Object[]{objectId, id.asString()}).toList());
    }

    private void persist(TypeDefinition type, List<Change> changes, ChangeSource source, Instant now) {
        if (changes.isEmpty()) return;
        boolean textChanged = writeRows(type, changes, now);
        recorder.objects(changes, source, now);
        if (textChanged) jobs.enqueueOnce(EMBED_JOB, type.id().toString(), Map.of("objectTypeId", type.id()));
        jobs.enqueue(RESOLVE_JOB, Map.of("ids", changes.stream().map(c -> c.after().getId()).toList()));
    }

    /** Writes the new state of the objects. Returns whether any text to embed has changed. */
    private boolean writeRows(TypeDefinition type, List<Change> changes, Instant now) {
        List<Change> created = changes.stream().filter(c -> c.operation() == Operation.CREATE).toList();
        List<ChangedRow> updated = changes.stream().filter(c -> c.operation() == Operation.UPDATE)
                .map(c -> new ChangedRow(c.after(), !EmbeddingService.objectText(c.before().getProperties())
                        .equals(EmbeddingService.objectText(c.after().getProperties())))).toList();
        jdbc.batchUpdate("""
                INSERT INTO ontology_objects (properties, primary_key, blocking_keys, schema_version, version,
                                              updated_at, created_at, object_type_id, id)
                VALUES (?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                """, created, 500, (ps, c) -> {
            bind(ps, type, c.after(), now);
            ps.setObject(7, now.atOffset(ZoneOffset.UTC));
            ps.setObject(8, type.id());
            ps.setObject(9, c.after().getId());
        });
        jdbc.batchUpdate("""
                UPDATE ontology_objects SET properties = ?::jsonb, primary_key = ?, blocking_keys = ?,
                       schema_version = ?, version = ?, updated_at = ?,
                       embedded_at = CASE WHEN ? THEN NULL ELSE embedded_at END
                 WHERE id = ?
                """, updated, 500, (ps, row) -> {
            bind(ps, type, row.object(), now);
            ps.setBoolean(7, row.textChanged());
            ps.setObject(8, row.object().getId());
        });
        return !created.isEmpty() || updated.stream().anyMatch(ChangedRow::textChanged);
    }

    private record ChangedRow(OntologyObject object, boolean textChanged) {}

    private static void bind(PreparedStatement ps, TypeDefinition type, OntologyObject object, Instant now)
            throws SQLException {
        Connection connection = ps.getConnection();
        ps.setString(1, object.getProperties().toString());
        ps.setString(2, primaryKey(type, object.getProperties()));
        ps.setArray(3, connection.createArrayOf("text", BlockingKeys.of(object.getProperties()).toArray()));
        ps.setInt(4, object.getSchemaVersion());
        ps.setLong(5, object.getVersion());
        ps.setObject(6, now.atOffset(ZoneOffset.UTC));
    }

    private void quarantine(TypeDefinition type, UUID objectId, ObjectNode unknown) {
        if (unknown.isEmpty()) return;
        jdbc.update("INSERT INTO rejected_records (object_type_id, object_id, record, reasons) VALUES (?, ?, ?::jsonb, ?::jsonb)",
                type.id(), objectId, unknown.toString(), mapper.writeValueAsString(unknown.propertyNames().stream()
                        .map(name -> new Violation(name, "is not a property of " + type.name())).toList()));
    }

    private PropertyValidator.Result checked(TypeDefinition type, ObjectNode current, JsonNode change) {
        PropertyValidator.Result result = apply(type, current, change, false);
        if (!result.valid()) throw invalid(type.name(), result.violations());
        return result;
    }

    private PropertyValidator.Result apply(TypeDefinition type, ObjectNode current, JsonNode change, boolean lenient) {
        PropertyValidator.Result result = PropertyValidator.apply(type, current, change, lenient);
        return result.valid() ? new PropertyValidator.Result((ObjectNode) canonical(result.properties()),
                result.unknown(), result.violations()) : result;
    }

    /** The form a value has after it was stored and read, so that equal values compare as equal. */
    private JsonNode canonical(JsonNode value) {
        return mapper.readTree(value.toString());
    }

    private static OntologyException invalid(String type, List<Violation> violations) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, "The properties do not fit " + type, violations, null);
    }

    private static OntologyException duplicateKey(TypeDefinition type, String key) {
        return new OntologyException(ErrorCode.CONFLICT, type.name() + " '" + key + "' already exists");
    }

    private static void checkVersion(OntologyObject current, Long expected) {
        if (expected != null && expected != current.getVersion()) {
            throw new OntologyException(ErrorCode.CONFLICT, "The object was changed in the meantime: version "
                    + current.getVersion() + " instead of " + expected);
        }
    }

    private static OntologyObject newObject(TypeDefinition type, ObjectNode properties, Instant now) {
        return OntologyObject.builder().id(UUID.randomUUID()).objectTypeId(type.id()).objectTypeName(type.name())
                .properties(properties).version(1).schemaVersion(type.schemaVersion())
                .createdAt(now).updatedAt(now).build();
    }

    private static OntologyObject nextVersion(TypeDefinition type, OntologyObject current, ObjectNode properties, Instant now) {
        return current.toBuilder().properties(properties).version(current.getVersion() + 1)
                .schemaVersion(type.schemaVersion()).updatedAt(now).build();
    }

    static String primaryKey(TypeDefinition type, JsonNode properties) {
        return type.primaryKey().map(p -> properties.get(p.name())).map(JsonNode::asString).orElse(null);
    }

    /** PostgreSQL keeps microseconds; what is returned has to equal what is read later. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
