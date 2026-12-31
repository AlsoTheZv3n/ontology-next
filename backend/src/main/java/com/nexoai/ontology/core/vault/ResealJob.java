package com.nexoai.ontology.core.vault;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault.Sealer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Looks through all stored data of a workspace and brings it into the form it should have: identifying values under
 * the active key, everything else in clear. Runs after a rotation, after a property became identifying, and once for
 * data from before encryption. Everything stays readable and writable meanwhile.
 *
 * This is about how values are stored, not what they are, so it leaves no history and no new versions.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ResealJob implements JobHandler {

    private static final String TYPE = TenantKeys.SWEEP;
    private static final int BATCH = 200;

    private final FieldVault vault;
    private final TenantKeys keys;
    private final ObjectWriter objects;
    private final JobQueue jobs;
    private final SystemWork systemWork;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PlatformTransactionManager transactions;

    @Override
    public String type() {
        return TYPE;
    }

    /** Gives the workspace a new key. The data follows in the background. */
    public int rotate() {
        int version = keys.rotate();
        audit.record("PRIVACY", "ENCRYPTION_KEY_ROTATED", "tenant", TenantContext.getTenantId(), Map.of("version", version));
        jobs.enqueueOnce(TYPE, TYPE, Map.of());
        return version;
    }

    /** More, or less, is to be encrypted than before. */
    public void refresh() {
        keys.unswept();
        jobs.enqueueOnce(TYPE, TYPE, Map.of());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void enqueueUnswept() {
        for (UUID tenant : systemWork.activeTenants()) {
            TenantContext.runAs(tenant, "system:encryption", () -> {
                if (keys.needsSweep()) jobs.enqueueOnce(TYPE, TYPE, Map.of());
            });
        }
    }

    @Override
    public void handle(JsonNode payload) {
        Resealed all = sweep();
        if (all.changed() > 0) log.info("Encrypted {} records of workspace {} with its active key", all.changed(), TenantContext.getTenantId());
        // What was written with the previous key while this ran, or was locked, is found by another round
        if (all.changed() > 0 || all.skipped() > 0 || !keys.settled()) jobs.enqueue(TYPE, TYPE, Map.of(), keys.settled() ? Duration.ofMillis(200) : keys.cacheTime());
        else keys.swept();
    }

    /** @param skipped rows that have to be changed, but somebody else was changing them; waiting could end in a deadlock */
    public record Resealed(int changed, int skipped) {
        public Resealed plus(Resealed other) {
            return new Resealed(changed + other.changed, skipped + other.skipped);
        }
    }

    Resealed sweep() {
        Map<UUID, Sealer> sealers = new HashMap<>();
        Function<UUID, Sealer> of = type -> sealers.computeIfAbsent(type, vault::sealer);
        Resealed all = new Resealed(0, 0);
        for (UUID type : jdbc.queryForList("SELECT id FROM object_types", UUID.class)) all = all.plus(objects.reseal(type));
        all = all.plus(properties("object_history", "(SELECT o.object_type_id FROM ontology_objects o WHERE o.id = x.object_id)", List.of("properties"), of))
                .plus(properties("action_log", "(SELECT a.target_object_type_id FROM action_types a WHERE a.id = x.action_type_id)", List.of("params", "before_state", "after_state"), of))
                .plus(sources(of)).plus(pendingLinks(of)).plus(merges(of)).plus(lineage(of))
                .plus(texts("agent_messages", "bigint", List.of("content"), List.of("tool_calls")))
                .plus(texts("agent_sessions", "uuid", List.of("pseudonyms"), List.of()))
                .plus(texts("agent_audit_log", "uuid", List.of("user_message", "agent_response"), List.of("tool_calls")))
                .plus(texts("rejected_records", "uuid", List.of("external_id"), List.of("record")))
                .plus(texts("cdc_dead_letter_queue", "uuid", List.of(), List.of("event_data")));
        return all.plus(files());
    }

    /** Columns that hold properties of an object. */
    private Resealed properties(String table, String type, List<String> columns, Function<UUID, Sealer> of) {
        String set = columns.stream().map(c -> c + " = ?::jsonb").collect(Collectors.joining(", "));
        return each(table, "uuid", type + " AS type_id, " + String.join(", ", columns), (rs, id) -> {
            Sealer sealer = of.apply(rs.getObject("type_id", UUID.class));
            List<Object> values = new ArrayList<>();
            boolean outdated = false;
            for (String column : columns) {
                JsonNode stored = json(rs, column);
                outdated |= stored != null && vault.outdated(sealer, stored);
                values.add(stored == null ? null : sealer.seal(vault.open(stored)).toString());
            }
            if (!outdated) return null;
            values.add(id);
            return new Change("UPDATE " + table + " SET " + set + " WHERE id = ?::uuid", values.toArray());
        });
    }

    private Resealed sources(Function<UUID, Sealer> of) {
        return each("object_sources", "uuid", "object_type_id, properties, external_id, external_ref", (rs, id) -> {
            Sealer sealer = of.apply(rs.getObject("object_type_id", UUID.class));
            JsonNode stored = json(rs, "properties");
            String externalId = rs.getString("external_id"), ref = rs.getString("external_ref");
            if (!vault.outdated(sealer, stored) && !outdated(sealer, ref)) return null;
            String plain = ref == null ? externalId : vault.openText(ref);
            return new Change("UPDATE object_sources SET properties = ?::jsonb, external_id = ?, external_ref = ? WHERE id = ?::uuid",
                    sealer.seal(vault.open(stored)).toString(), sealer.externalId(plain), sealer.externalRef(plain), id);
        });
    }

    private Resealed pendingLinks(Function<UUID, Sealer> of) {
        return each("pending_links", "uuid", "other_type_id, other_external_id, other_external_ref", (rs, id) -> {
            Sealer sealer = of.apply(rs.getObject("other_type_id", UUID.class));
            String externalId = rs.getString("other_external_id"), ref = rs.getString("other_external_ref");
            if (!outdated(sealer, ref)) return null;
            String plain = ref == null ? externalId : vault.openText(ref);
            return new Change("UPDATE pending_links SET other_external_id = ?, other_external_ref = ? WHERE id = ?::uuid", sealer.externalId(plain), sealer.externalRef(plain), id);
        });
    }

    private boolean outdated(Sealer sealer, String ref) {
        return sealer.active() != (ref != null) || ref != null && vault.outdated(ref);
    }

    /** What is needed to undo a merge. */
    private Resealed merges(Function<UUID, Sealer> of) {
        return each("resolution_decisions", "uuid", "object_type_id, merge_data", (rs, id) -> {
            if (!(json(rs, "merge_data") instanceof ObjectNode moved)) return null;
            Sealer sealer = of.apply(rs.getObject("object_type_id", UUID.class));
            boolean outdated = false;
            for (String part : ObjectWriter.MERGED_PROPERTIES) {
                if (!(moved.get(part) instanceof ObjectNode stored) || !vault.outdated(sealer, stored)) continue;
                outdated = true;
                moved.set(part, sealer.seal(vault.open(stored)));
            }
            return outdated ? new Change("UPDATE resolution_decisions SET merge_data = ?::jsonb WHERE id = ?::uuid", moved.toString(), id) : null;
        });
    }

    /** Values become hashes. Those that are hashes already stay: what they stood for is not known here. */
    private Resealed lineage(Function<UUID, Sealer> of) {
        return each("property_lineage", "uuid", "(SELECT o.object_type_id FROM ontology_objects o WHERE o.id = x.object_id) AS type_id, property_name, old_value, new_value", (rs, id) -> {
            Sealer sealer = of.apply(rs.getObject("type_id", UUID.class));
            String property = rs.getString("property_name"), before = rs.getString("old_value"), after = rs.getString("new_value");
            if (!sealer.covers(property) || FieldVault.isTrace(before) && FieldVault.isTrace(after)) return null;
            return new Change("UPDATE property_lineage SET old_value = ?, new_value = ? WHERE id = ?::uuid",
                    FieldVault.isTrace(before) ? before : sealer.trace(property, before), FieldVault.isTrace(after) ? after : sealer.trace(property, after), id);
        });
    }

    /** Columns that are encrypted as a whole. */
    private Resealed texts(String table, String idType, List<String> texts, List<String> documents) {
        List<String> columns = Stream.concat(texts.stream(), documents.stream()).toList();
        String set = Stream.concat(texts.stream().map(c -> c + " = ?"), documents.stream().map(c -> c + " = ?::jsonb")).collect(Collectors.joining(", "));
        return each(table, idType, String.join(", ", columns), (rs, id) -> {
            boolean outdated = false;
            List<Object> values = new ArrayList<>();
            for (String column : texts) {
                String stored = rs.getString(column);
                outdated |= stored != null && (!FieldVault.isSealed(stored) || vault.outdated(stored));
                values.add(vault.sealText(vault.openText(stored)));
            }
            for (String column : documents) {
                JsonNode stored = json(rs, column);
                outdated |= stored != null && (!FieldVault.isSealed(stored) || vault.outdated(stored.path(FieldVault.SEALED).stringValue()));
                values.add(stored == null ? null : vault.sealDocument(vault.openDocument(rs.getString(column))).toString());
            }
            if (!outdated) return null;
            values.add(id);
            return new Change("UPDATE " + table + " SET " + set + " WHERE id = ?::" + idType, values.toArray());
        });
    }

    private Resealed files() {
        int changed = 0, active = keys.active().version();
        while (true) {
            Integer done = new TransactionTemplate(transactions).execute(status -> {
                record Chunk(UUID file, int seq, byte[] content, Integer key) {}
                List<Chunk> chunks = jdbc.query("SELECT file_id, seq, content, key_version FROM stored_file_chunks WHERE key_version IS DISTINCT FROM ? LIMIT 10 FOR UPDATE SKIP LOCKED",
                        (rs, i) -> new Chunk(rs.getObject(1, UUID.class), rs.getInt(2), rs.getBytes(3), rs.getObject(4, Integer.class)), active);
                for (Chunk c : chunks) {
                    String context = FileStorage.context(c.file(), c.seq());
                    FieldVault.SealedBytes sealed = vault.sealBytes(vault.openBytes(c.content(), c.key(), context), context);
                    jdbc.update("UPDATE stored_file_chunks SET content = ?, key_version = ? WHERE file_id = ? AND seq = ?", sealed.content(), sealed.keyVersion(), c.file(), c.seq());
                }
                return chunks.size();
            });
            if (done == 0) return new Resealed(changed, jdbc.queryForObject("SELECT count(*) FROM stored_file_chunks WHERE key_version IS DISTINCT FROM ?", Integer.class, active));
            changed += done;
        }
    }

    private record Change(String sql, Object... values) {}

    private interface Check {
        /** Null if the row is as it should be. */
        Change check(ResultSet rs, String id) throws SQLException;
    }

    /** Small transactions, so that nobody waits for long. */
    private Resealed each(String table, String idType, String columns, Check check) {
        int changed = 0, skipped = 0;
        String select = "SELECT x.id::text AS row_id, " + columns + " FROM " + table + " x WHERE (?::text IS NULL OR x.id > ?::" + idType + ")";
        String[] last = {null};
        while (true) {
            String before = last[0];
            Set<String> seen = new HashSet<>();
            changed += new TransactionTemplate(transactions).execute(status -> {
                List<Change> changes = new ArrayList<>();
                jdbc.query(select + " ORDER BY x.id LIMIT " + BATCH + " FOR UPDATE OF x SKIP LOCKED", rs -> {
                    last[0] = rs.getString("row_id");
                    seen.add(last[0]);
                    Change change = check.check(rs, last[0]);
                    if (change != null) changes.add(change);
                }, before, before);
                changes.forEach(c -> jdbc.update(c.sql(), c.values()));
                return changes.size();
            });
            boolean end = seen.size() < BATCH;
            int[] left = {0};
            jdbc.query(select + " AND (? OR x.id <= ?::" + idType + ") AND x.id <> ALL(?::" + idType + "[])", rs -> {
                if (check.check(rs, rs.getString("row_id")) != null) left[0]++;
            }, before, before, end, last[0], seen.toArray(String[]::new));
            skipped += left[0];
            if (end) return new Resealed(changed, skipped);
        }
    }

    private JsonNode json(ResultSet rs, String column) throws SQLException {
        String value = rs.getString(column);
        return value == null ? null : mapper.readTree(value);
    }
}
