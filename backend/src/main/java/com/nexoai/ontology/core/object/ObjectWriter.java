package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.entityresolution.BlockingKeys;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.functions.ComputedProperties.Calculator;
import com.nexoai.ontology.core.functions.ComputedProperties;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.lineage.LineageService.SourceType;
import com.nexoai.ontology.core.medical.MedicalData;
import com.nexoai.ontology.core.ml.EmbeddingService;
import com.nexoai.ontology.core.object.ChangeRecorder.Change;
import com.nexoai.ontology.core.object.ChangeRecorder.Operation;
import com.nexoai.ontology.core.object.Survivorship.Statement;
import com.nexoai.ontology.core.observation.ObservationStore;
import com.nexoai.ontology.core.schema.Lifecycle;
import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import com.nexoai.ontology.core.vault.ResealJob;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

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
    public static final String RESOLVE_JOB = JobQueue.RESOLVE;
    /** Parts of what {@link #merge} returns that hold properties. */
    public static final List<String> MERGED_PROPERTIES = List.of("winnerProperties", "mergedProperties");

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
    private final Survivorship survivorship;
    private final ObservationStore observations;
    private final PlanLimits limits;
    private final MedicalData medical;
    private final JobQueue jobs;
    private final AuditEventService audit;
    private final PlatformTransactionManager transactions;
    private final FieldVault vault;
    private final ComputedProperties computed;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OntologyObject create(String typeName, JsonNode properties, ChangeSource source) {
        TypeDefinition type = schema.type(typeName);
        if (type.clinical()) medical.check(null);
        Calculator formulas = computed.of(type);
        PropertyValidator.Result result = checked(type, formulas, null, begin(type, properties));
        String key = primaryKey(type, result.properties());
        if (key != null && !store.byPrimaryKeys(type.id(), List.of(key)).isEmpty()) throw duplicateKey(type, key);
        limits.checkObjects(1);
        Instant now = now();
        OntologyObject created = newObject(type, formulas, result.properties(), now);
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
        if (type.clinical()) medical.check(null);
        Calculator formulas = computed.of(type);
        PropertyValidator.Result result = checked(type, formulas, (ObjectNode) current.getProperties(), change);
        quarantine(type, id, result.unknown());
        if (result.properties().equals(current.getProperties())) return current;
        Lifecycle.Transition step = transition(type, current.getProperties(), result.properties(), source);
        if (step != null) {
            audit.record("DATA", "STATE_CHANGED", "object", id, Map.of("objectType", type.name(), "from", String.valueOf(step.from()), "to", step.to()));
        }
        String key = primaryKey(type, result.properties());
        if (key != null) {
            UUID holder = store.byPrimaryKeys(type.id(), List.of(key)).get(key);
            if (holder != null && !holder.equals(current.getId())) throw duplicateKey(type, key);
        }
        Instant now = now();
        OntologyObject updated = nextVersion(type, formulas, current, result.properties(), now);
        persist(type, List.of(new Change(Operation.UPDATE, current, updated)), source, now);
        return updated;
    }

    /** A new object is in the first state of its lifecycle. */
    private JsonNode begin(TypeDefinition type, JsonNode properties) {
        Lifecycle lifecycle = type.lifecycle();
        if (lifecycle == null || !(properties instanceof ObjectNode given)) return properties;
        String state = state(given, lifecycle);
        if (state == null) return given.deepCopy().put(lifecycle.property(), lifecycle.initial());
        if (!state.equals(lifecycle.initial())) {
            throw new OntologyException(ErrorCode.INVALID_TRANSITION, "A new " + type.name() + " is " + lifecycle.initial() + ", not " + state,
                    List.of(new Lifecycle.Transition(null, lifecycle.initial(), null)), null);
        }
        return properties;
    }

    /** The step in the lifecycle that a change makes, or null if it makes none. Fails if there is no such step. */
    public static Lifecycle.Transition transition(TypeDefinition type, JsonNode before, JsonNode after, ChangeSource source) {
        Lifecycle lifecycle = type.lifecycle();
        if (lifecycle == null) return null;
        String from = state(before, lifecycle), to = state(after, lifecycle);
        if (Objects.equals(from, to)) return null;
        List<Lifecycle.Transition> possible = lifecycle.from(from);
        Lifecycle.Transition way = possible.stream().filter(t -> t.to().equals(to)).findFirst()
                .orElseThrow(() -> new OntologyException(ErrorCode.INVALID_TRANSITION, "A " + type.name() + " cannot go from " + from + " to " + to, possible, null));
        if (way.action() != null && !(source.type() == SourceType.ACTION && way.action().equals(source.name()))) {
            throw new OntologyException(ErrorCode.INVALID_TRANSITION, "Only the action " + way.action() + " takes a " + type.name() + " from " + from + " to " + to, possible, null);
        }
        return way;
    }

    private static String state(JsonNode properties, Lifecycle lifecycle) {
        return properties.path(lifecycle.property()).asString(null);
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
                """, run, typeId, dataSourceId, vault.externalIds(typeId, externalIds).stored());
    }

    /**
     * Deletes the objects of a type that a full load did not contain.
     *
     * @param startedAt of the load; records that arrived since then in another way are kept
     */
    public int deleteMissing(UUID dataSourceId, UUID typeId, UUID run, Instant startedAt, int limit, ChangeSource source) {
        return withdraw(jdbc.query("""
                DELETE FROM object_sources WHERE id IN (
                    SELECT id FROM object_sources WHERE data_source_id = ? AND object_type_id = ?
                       AND last_seen_run IS DISTINCT FROM ? AND last_seen_at < ? LIMIT ?)
                RETURNING object_id, properties
                """, this::gone, dataSourceId, typeId, run, startedAt.atOffset(ZoneOffset.UTC), limit), dataSourceId, typeId, source);
    }

    /** Deletes an object because its source did. */
    public boolean deleteFromSource(UUID dataSourceId, UUID typeId, String externalId, ChangeSource source) {
        return withdraw(jdbc.query("""
                DELETE FROM object_sources WHERE data_source_id = ? AND object_type_id = ? AND external_id = ANY(?) RETURNING object_id, properties
                """, this::gone, dataSourceId, typeId, vault.externalIds(typeId, List.of(externalId)).stored()), dataSourceId, typeId, source) > 0;
    }

    /** Deletes what a source delivered of a type, at most {@code limit} records. Returns how many. */
    public int deleteFromSource(UUID dataSourceId, UUID typeId, int limit, ChangeSource source) {
        return withdraw(jdbc.query("""
                DELETE FROM object_sources WHERE id IN (SELECT id FROM object_sources WHERE data_source_id = ? AND object_type_id = ? LIMIT ?)
                RETURNING object_id, properties
                """, this::gone, dataSourceId, typeId, limit), dataSourceId, typeId, source);
    }

    /** A record that a source had. */
    private record Gone(UUID objectId, JsonNode properties) {}

    private Gone gone(ResultSet rs, int row) throws SQLException {
        return new Gone(rs.getObject(1, UUID.class), vault.read(rs.getString(2)));
    }

    /** An object with another source stays, without the values that only this source had. */
    private int withdraw(List<Gone> gone, UUID dataSourceId, UUID typeId, ChangeSource source) {
        if (gone.isEmpty()) return 0;
        Map<UUID, OntologyObject> objects = store.byIdsForUpdate(gone.stream().map(Gone::objectId).distinct().toList());
        Set<UUID> kept = new HashSet<>(jdbc.queryForList("SELECT DISTINCT object_id FROM object_sources WHERE object_id = ANY(?)",
                UUID.class, (Object) objects.keySet().toArray(UUID[]::new)));
        delete(objects.values().stream().filter(o -> !kept.contains(o.getId())).toList(), source);
        if (kept.isEmpty()) return gone.size();

        TypeDefinition type = schema.type(typeId);
        Map<UUID, List<Statement>> others = survivorship.statements(kept);
        Statement own = survivorship.own(dataSourceId);
        Instant now = now();
        Calculator formulas = computed.of(type);
        Map<UUID, Change> changes = new LinkedHashMap<>();
        for (Gone record : gone) {
            OntologyObject current = objects.get(record.objectId());
            if (current == null || !kept.contains(record.objectId())) continue;
            Change earlier = changes.get(current.getId());
            ObjectNode properties = (ObjectNode) (earlier == null ? current : earlier.after()).getProperties();
            JsonNode change = survivorship.withdraw(type, properties, record.properties(), own, others.getOrDefault(current.getId(), List.of()));
            PropertyValidator.Result result = apply(type, formulas, properties, change, true);
            if (!result.valid() || result.properties().equals(properties)) continue;   // a required value that nobody else has stays
            changes.put(current.getId(), new Change(Operation.UPDATE, current, nextVersion(type, formulas, current, result.properties(), now)));
        }
        persist(type, List.copyOf(changes.values()), source, now);
        return gone.size();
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
        if (type.clinical()) medical.check(dataSourceId);
        // Two loads of the same source would otherwise both create an object for a new id
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { },
                TenantContext.getTenantId() + "/" + type.id() + "/" + dataSourceId);
        Instant now = now();
        Map<String, SourceRow> known = sourceRows(type.id(), dataSourceId, records);
        Map<Integer, UUID> matched = matchPrimaryKeys(type, dataSourceId, records, known);
        Set<UUID> concerned = new HashSet<>(matched.values());
        known.values().forEach(row -> concerned.add(row.objectId()));
        Map<UUID, OntologyObject> objects = store.byIdsForUpdate(concerned);
        Map<UUID, List<Statement>> statements = survivorship.statements(objects.keySet());
        Statement own = survivorship.own(dataSourceId);
        FieldVault.Sealer sealer = vault.sealer(type.id());
        Calculator formulas = computed.of(type);

        UUID[] ids = new UUID[records.size()];
        List<Rejection> rejected = new ArrayList<>();
        List<Change> changes = new ArrayList<>();
        Map<Integer, String> keys = new LinkedHashMap<>();       // record index -> primary key
        Map<Integer, Change> changeOf = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        List<Object[]> newSources = new ArrayList<>(), changedSources = new ArrayList<>();
        List<UUID> seenSources = new ArrayList<>();
        Map<String, UUID> arrived = new LinkedHashMap<>();       // ids that are new at this source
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
            UUID match = row == null ? matched.get(i) : row.objectId();
            OntologyObject current = match == null ? null : objects.get(match);
            if (row != null) seenSources.add(row.id());
            if (!record.properties().isObject()) {
                rejected.add(new Rejection(i, record.externalId(),
                        List.of(new Violation("properties", "has to be a JSON object"))));
                continue;
            }
            JsonNode state = canonical(record.properties());
            if (current != null && row != null && (row.suppressed() || state.equals(row.properties()))) {
                ids[i] = current.getId();
                continue;
            }
            JsonNode change = current == null ? state
                    : row == null ? survivorship.contribute(type, (ObjectNode) current.getProperties(), state, own, statements.getOrDefault(current.getId(), List.of()))
                    : survivorship.change(type, row.properties(), state, own, statements.getOrDefault(current.getId(), List.of()).stream()
                            .filter(s -> !Objects.equals(s.dataSourceId(), dataSourceId)).toList());
            PropertyValidator.Result result = apply(type, formulas,
                    current == null ? null : (ObjectNode) current.getProperties(), change, lenient);
            if (!result.valid()) {
                rejected.add(new Rejection(i, record.externalId(), result.violations()));
                continue;
            }
            if (current == null) {
                OntologyObject created = newObject(type, formulas, result.properties(), now);
                changeOf.put(i, new Change(Operation.CREATE, null, created));
                ids[i] = created.getId();
                newSources.add(source(sealer, created.getId(), type, dataSourceId, record.externalId(), state, run));
                arrived.put(record.externalId(), created.getId());
            } else {
                ids[i] = current.getId();
                if (row != null) {
                    changedSources.add(new Object[]{sealer.seal(state).toString(), row.id()});
                } else {
                    newSources.add(source(sealer, current.getId(), type, dataSourceId, record.externalId(), state, run));
                    arrived.put(record.externalId(), current.getId());
                }
                if (!result.properties().equals(current.getProperties())) {
                    // Several records can lead to one object after a merge; they make one change
                    Integer earlier = changedIn.put(current.getId(), i);
                    OntologyObject base = earlier == null ? current : changeOf.remove(earlier).before();
                    OntologyObject updated = nextVersion(type, formulas, base, result.properties(), now);
                    changeOf.put(i, new Change(Operation.UPDATE, base, updated));
                    objects.put(current.getId(), updated);
                }
            }
            String key = primaryKey(type, result.properties());
            if (key != null && changeOf.containsKey(i)) keys.put(i, key);
            if (!result.unknown().isEmpty()) unknown.put(i, result.unknown());
        }

        rejectDuplicateKeys(type, records, keys, changeOf, ids, rejected, newSources);
        arrived.values().retainAll(newSources.stream().map(row -> row[0]).collect(Collectors.toSet()));
        changes.addAll(changeOf.values());
        int created = (int) changes.stream().filter(c -> c.operation() == Operation.CREATE).count();
        if (created > 0) limits.checkObjects(created);
        persist(type, changes, source, now);
        jdbc.batchUpdate("""
                INSERT INTO object_sources (object_id, object_type_id, data_source_id, external_id, external_ref, properties, last_seen_run)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                """, newSources);
        jdbc.batchUpdate("UPDATE object_sources SET properties = ?::jsonb WHERE id = ?", changedSources);
        jdbc.update("UPDATE object_sources SET last_seen_at = now(), last_seen_run = ? WHERE id = ANY(?)",
                run, seenSources.toArray(UUID[]::new));
        unknown.forEach((index, extra) -> {
            if (ids[index] != null) quarantine(type, ids[index], extra);
        });
        links.resolvePending(type.id(), dataSourceId, arrived, source);

        List<UUID> result = Arrays.asList(ids);
        int written = changes.size();
        int unchanged = records.size() - rejected.size() - written;
        return new UpsertResult(created, written - created, unchanged, result, rejected);
    }

    /**
     * Records that are new for this source, but name the primary key of an object that is there already, because another source or a
     * person created it. They describe the same object. By index of the record.
     */
    private Map<Integer, UUID> matchPrimaryKeys(TypeDefinition type, UUID dataSourceId, List<SourceRecord> records, Map<String, SourceRow> known) {
        Property property = type.primaryKey().orElse(null);
        if (property == null) return Map.of();
        Map<Integer, String> keys = new LinkedHashMap<>();
        for (int i = 0; i < records.size(); i++) {
            SourceRecord record = records.get(i);
            JsonNode value = record.externalId() == null || known.containsKey(record.externalId()) || record.properties() == null ? null : record.properties().get(property.name());
            if (value == null || value.isNull()) continue;
            try {
                keys.put(i, PropertyValidator.toStored(property, value).asString());
            } catch (IllegalArgumentException e) {
                // the record is refused later, with this reason
            }
        }
        Map<String, UUID> holders = store.byPrimaryKeys(type.id(), new HashSet<>(keys.values()));
        if (holders.isEmpty()) return Map.of();
        // Within one source, two records with the same key are a mistake
        Set<UUID> taken = new HashSet<>(jdbc.queryForList("SELECT object_id FROM object_sources WHERE object_id = ANY(?) AND data_source_id IS NOT DISTINCT FROM ?::uuid",
                UUID.class, holders.values().toArray(UUID[]::new), dataSourceId));
        Map<Integer, UUID> matched = new HashMap<>();
        keys.forEach((index, key) -> {
            UUID holder = holders.get(key);
            if (holder != null && taken.add(holder)) matched.put(index, holder);
        });
        return matched;
    }

    private static Object[] source(FieldVault.Sealer sealer, UUID objectId, TypeDefinition type, UUID dataSourceId, String externalId, JsonNode properties, UUID run) {
        return new Object[]{objectId, type.id(), dataSourceId, sealer.externalId(externalId), sealer.externalRef(externalId), sealer.seal(properties).toString(), run};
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
            Property property = type.primaryKey().orElseThrow();
            rejected.add(new Rejection(index, records.get(index).externalId(),
                    List.of(new Violation(property.name(), shown(property, key) + "already belongs to another " + type.name()))));
            UUID refused = ids[index];
            newSources.removeIf(row -> row[0].equals(refused));
            changeOf.remove(index);
            ids[index] = null;
        });
    }

    private Map<String, SourceRow> sourceRows(UUID typeId, UUID dataSourceId, List<SourceRecord> records) {
        Map<String, SourceRow> rows = new HashMap<>();
        FieldVault.Lookup ids = vault.externalIds(typeId, records.stream().map(SourceRecord::externalId).toList());
        jdbc.query("""
                SELECT id, object_id, external_id, properties, suppressed FROM object_sources
                 WHERE object_type_id = ? AND data_source_id IS NOT DISTINCT FROM ?::uuid AND external_id = ANY(?)
                """, rs -> {
            rows.put(ids.original(rs.getString("external_id")), new SourceRow(rs.getObject("id", UUID.class),
                    rs.getObject("object_id", UUID.class), vault.read(rs.getString("properties")),
                    rs.getBoolean("suppressed")));
        }, typeId, dataSourceId, ids.stored());
        return rows;
    }

    /**
     * Merges {@code loserId} into {@code winnerId}: {@link Survivorship} decides which values
     * remain. Links, source records, values over time and comments move, and the id of the loser leads to the winner.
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
        Map<UUID, List<Statement>> statements = survivorship.statements(both.keySet());
        ObjectNode combined = survivorship.combine(type, (ObjectNode) winner.getProperties(), statements.getOrDefault(winnerId, List.of()),
                (ObjectNode) loser.getProperties(), statements.getOrDefault(loserId, List.of()));
        ObjectNode moved = mapper.createObjectNode();
        FieldVault.Sealer sealer = vault.sealer(type.id());
        moved.set(MERGED_PROPERTIES.get(0), sealer.seal(winner.getProperties()));
        moved.set(MERGED_PROPERTIES.get(1), sealer.seal(combined));
        moved.set("links", mapper.valueToTree(links.move(loserId, winnerId)));
        moved.set("sources", mapper.valueToTree(jdbc.queryForList(
                "UPDATE object_sources SET object_id = ? WHERE object_id = ? RETURNING id", UUID.class, winnerId, loserId)));
        moved.set("comments", mapper.valueToTree(jdbc.queryForList(
                "UPDATE object_comments SET object_id = ? WHERE object_id = ? RETURNING id", UUID.class, winnerId, loserId)));
        observations.move(loserId, winnerId);

        Instant now = now();
        jdbc.update("""
                UPDATE ontology_objects SET deleted_at = ?, merged_into = ?, merged_at = ?, merged_by = ?,
                       updated_at = ?, version = version + 1 WHERE id = ?
                """, now.atOffset(ZoneOffset.UTC), winnerId, now.atOffset(ZoneOffset.UTC),
                TenantContext.getCurrentUser(), now.atOffset(ZoneOffset.UTC), loserId);
        List<Change> changes = new ArrayList<>(List.of(new Change(Operation.DELETE, loser, null)));
        if (!combined.equals(winner.getProperties())) {
            Change change = new Change(Operation.UPDATE, winner, nextVersion(type, computed.of(type), winner, combined, now));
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
        observations.moveBack(loserId, winnerId);

        OntologyObject loser = store.get(loserId);
        List<Change> changes = new ArrayList<>(List.of(new Change(Operation.RESTORE, null, loser)));
        OntologyObject winner = store.getForUpdate(winnerId);
        ObjectNode original = ((ObjectNode) winner.getProperties()).deepCopy();
        JsonNode winnerProperties = vault.open(moved.path(MERGED_PROPERTIES.get(0)));
        vault.open(moved.path(MERGED_PROPERTIES.get(1))).properties().forEach(e -> {
            if (!e.getValue().equals(original.get(e.getKey()))) return;
            JsonNode earlier = winnerProperties.get(e.getKey());
            if (earlier == null) original.remove(e.getKey());
            else original.set(e.getKey(), earlier);
        });
        if (!original.equals(winner.getProperties())) {
            TypeDefinition type = schema.type(winner.getObjectTypeId());
            Change change = new Change(Operation.UPDATE, winner, nextVersion(type, computed.of(type), winner, original, now));
            writeRows(type, List.of(change), now);
            changes.add(change);
        }
        recorder.objects(changes, source, now);
    }

    /**
     * Calculates the computed properties of up to 200 objects again.
     *
     * @param after the last object that was done, or an id of zeros
     * @return the last object that is done now; null if there are no more
     */
    public UUID recompute(UUID typeId, UUID after) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM ontology_objects WHERE object_type_id = ? AND id > ? AND deleted_at IS NULL ORDER BY id LIMIT 200", UUID.class, typeId, after);
        if (ids.isEmpty()) return null;
        TypeDefinition type = schema.type(typeId);
        Calculator formulas = computed.of(type);
        Instant now = now();
        persist(type, store.byIdsForUpdate(ids).values().stream().map(o -> new Change(Operation.UPDATE, o, nextVersion(type, formulas, o, (ObjectNode) o.getProperties(), now)))
                .filter(c -> !c.after().getProperties().equals(c.before().getProperties())).toList(), ChangeSource.system("formula"), now);
        return ids.getLast();
    }

    /** After the match rules of a type changed. The objects themselves stay as they are. */
    public void refreshBlockingKeys(TypeDefinition type) {
        UUID last = new UUID(0, 0);
        FieldVault.Sealer sealer = vault.sealer(type.id());
        while (true) {
            Map<UUID, Set<String>> keys = new LinkedHashMap<>();
            jdbc.query("SELECT id, properties FROM ontology_objects WHERE object_type_id = ? AND id > ? AND deleted_at IS NULL ORDER BY id LIMIT 500", rs -> {
                keys.put(rs.getObject(1, UUID.class), sealer.blockingKeys(BlockingKeys.of(vault.read(rs.getString(2)), type.matchRules())));
            }, type.id(), last);
            if (keys.isEmpty()) return;
            jdbc.batchUpdate("UPDATE ontology_objects SET blocking_keys = ? WHERE id = ?", keys.entrySet().stream()
                    .map(e -> new Object[]{e.getValue().toArray(String[]::new), e.getKey()}).toList());
            last = List.copyOf(keys.keySet()).getLast();
        }
    }

    /**
     * Stores the objects of a type in the form that {@link FieldVault} gives them now. Changes no values, so there is no new version.
     *
     * @return how many objects were stored in another form
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ResealJob.Resealed reseal(UUID typeId) {
        MatchRules rules = schema.types().stream().filter(t -> t.id().equals(typeId)).findFirst().map(TypeDefinition::matchRules).orElse(null);
        String key = jdbc.queryForList("SELECT api_name FROM property_types WHERE object_type_id = ? AND is_primary_key", String.class, typeId).stream().findFirst().orElse(null);
        FieldVault.Sealer sealer = vault.sealer(typeId);
        TransactionTemplate batch = new TransactionTemplate(transactions);
        UUID[] last = {new UUID(0, 0)};
        String select = "SELECT id, properties FROM ontology_objects WHERE object_type_id = ? AND id > ?";
        int changed = 0, skipped = 0;
        while (true) {
            UUID before = last[0];
            Set<UUID> seen = new HashSet<>();
            changed += batch.execute(status -> {
                List<Object[]> rows = new ArrayList<>();
                jdbc.query(select + " ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED", rs -> {
                    last[0] = rs.getObject(1, UUID.class);
                    seen.add(last[0]);
                    JsonNode stored = mapper.readTree(rs.getString(2));
                    if (!vault.outdated(sealer, stored)) return;
                    JsonNode properties = vault.open(stored);
                    rows.add(new Object[]{sealer.seal(properties).toString(), key == null ? null : sealer.key(key, properties.path(key).asString(null)),
                            sealer.blockingKeys(BlockingKeys.of(properties, rules)).toArray(String[]::new), last[0]});
                }, typeId, before);
                // The embedding of a value that has become identifying has to go as well
                jdbc.batchUpdate("UPDATE ontology_objects SET properties = ?::jsonb, primary_key = ?, blocking_keys = ?, embedded_at = NULL WHERE id = ?", rows);
                return rows.size();
            });
            boolean end = seen.size() < 200;
            skipped += (int) jdbc.query(select + " AND (? OR id <= ?) AND id <> ALL(?)", (rs, i) -> vault.outdated(sealer, mapper.readTree(rs.getString(2))),
                    typeId, before, end, last[0], seen.toArray(UUID[]::new)).stream().filter(outdated -> outdated).count();
            if (end) break;
        }
        if (changed > 0) jobs.enqueueOnce(EMBED_JOB, typeId.toString(), Map.of("objectTypeId", typeId));
        return new ResealJob.Resealed(changed, skipped);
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
        FieldVault.Sealer sealer = vault.sealer(type.id());
        List<ChangedRow> updated = changes.stream().filter(c -> c.operation() == Operation.UPDATE)
                .map(c -> new ChangedRow(c.after(), !EmbeddingService.objectText(c.before().getProperties(), sealer::covers)
                        .equals(EmbeddingService.objectText(c.after().getProperties(), sealer::covers)))).toList();
        jdbc.batchUpdate("""
                INSERT INTO ontology_objects (properties, primary_key, blocking_keys, schema_version, version,
                                              updated_at, created_at, object_type_id, id)
                VALUES (?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)
                """, created, 500, (ps, c) -> {
            bind(ps, type, sealer, c.after(), now);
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
            bind(ps, type, sealer, row.object(), now);
            ps.setBoolean(7, row.textChanged());
            ps.setObject(8, row.object().getId());
        });
        return !created.isEmpty() || updated.stream().anyMatch(ChangedRow::textChanged);
    }

    private record ChangedRow(OntologyObject object, boolean textChanged) {}

    private static void bind(PreparedStatement ps, TypeDefinition type, FieldVault.Sealer sealer, OntologyObject object, Instant now)
            throws SQLException {
        Connection connection = ps.getConnection();
        ps.setString(1, sealer.seal(object.getProperties()).toString());
        ps.setString(2, type.primaryKey().map(p -> sealer.key(p.name(), primaryKey(type, object.getProperties()))).orElse(null));
        ps.setArray(3, connection.createArrayOf("text", sealer.blockingKeys(BlockingKeys.of(object.getProperties(), type.matchRules())).toArray()));
        ps.setInt(4, object.getSchemaVersion());
        ps.setLong(5, object.getVersion());
        ps.setObject(6, now.atOffset(ZoneOffset.UTC));
    }

    private void quarantine(TypeDefinition type, UUID objectId, ObjectNode unknown) {
        if (unknown.isEmpty()) return;
        jdbc.update("INSERT INTO rejected_records (object_type_id, object_id, record, reasons) VALUES (?, ?, ?::jsonb, ?::jsonb)",
                type.id(), objectId, vault.sealDocument(unknown).toString(), mapper.writeValueAsString(unknown.propertyNames().stream()
                        .map(name -> new Violation(name, "is not a property of " + type.name())).toList()));
    }

    private PropertyValidator.Result checked(TypeDefinition type, Calculator formulas, ObjectNode current, JsonNode change) {
        PropertyValidator.Result result = apply(type, formulas, current, change, false);
        if (!result.valid()) throw invalid(type.name(), result.violations());
        return result;
    }

    private PropertyValidator.Result apply(TypeDefinition type, Calculator formulas, ObjectNode current, JsonNode change, boolean lenient) {
        List<String> refused = new ArrayList<>();
        PropertyValidator.Result result = PropertyValidator.apply(type, current, formulas.without(change, current, refused), lenient);
        // An export contains calculated values; whoever is lenient gets them calculated again
        if (!refused.isEmpty() && !lenient) {
            List<Violation> violations = new ArrayList<>(result.violations());
            refused.forEach(name -> violations.add(new Violation(name, "is calculated by a formula")));
            return new PropertyValidator.Result(result.properties(), result.unknown(), violations);
        }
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
        String shown = shown(type.primaryKey().orElseThrow(), key);
        return new OntologyException(ErrorCode.CONFLICT, type.name() + " " + (shown.isEmpty() ? "with this " + type.primaryKey().orElseThrow().name() + " " : shown) + "already exists");
    }

    /** Messages end up in logs and in lists of rejected records, so they do not name people. */
    private static String shown(Property property, String value) {
        return property.sensitivity() == Sensitivity.IDENTIFYING ? "" : "'" + value + "' ";
    }

    private static void checkVersion(OntologyObject current, Long expected) {
        if (expected != null && expected != current.getVersion()) {
            throw new OntologyException(ErrorCode.CONFLICT, "The object was changed in the meantime: version "
                    + current.getVersion() + " instead of " + expected);
        }
    }

    private OntologyObject newObject(TypeDefinition type, Calculator formulas, ObjectNode properties, Instant now) {
        UUID id = UUID.randomUUID();
        return OntologyObject.builder().id(id).objectTypeId(type.id()).objectTypeName(type.name())
                .properties(filled(formulas, properties, id)).version(1).schemaVersion(type.schemaVersion())
                .createdAt(now).updatedAt(now).build();
    }

    private OntologyObject nextVersion(TypeDefinition type, Calculator formulas, OntologyObject current, ObjectNode properties, Instant now) {
        return current.toBuilder().properties(filled(formulas, properties, current.getId())).version(current.getVersion() + 1)
                .schemaVersion(type.schemaVersion()).updatedAt(now).build();
    }

    private JsonNode filled(Calculator formulas, ObjectNode properties, UUID id) {
        return formulas.active() ? canonical(formulas.fill(properties, id)) : properties;
    }

    static String primaryKey(TypeDefinition type, JsonNode properties) {
        return type.primaryKey().map(p -> properties.get(p.name())).map(JsonNode::asString).orElse(null);
    }

    /** PostgreSQL keeps microseconds; what is returned has to equal what is read later. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
