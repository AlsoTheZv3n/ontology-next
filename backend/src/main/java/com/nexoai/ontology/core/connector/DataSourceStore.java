package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.crypto.SecretFields;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.json.StorableJson;
import com.nexoai.ontology.core.observation.ObservationStore;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Data sources and their runs in the database. */
@Repository
@RequiredArgsConstructor
public class DataSourceStore implements SecretHolder {

    public record RejectedRecord(UUID id, UUID runId, String externalId, JsonNode record, List<Violation> reasons, Instant createdAt) {}

    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SecretFields secretFields;
    private final List<DataSourceConnector> connectors;

    // Definitions ----------------------------------------------------------------------------------

    public List<DataSource> all() {
        return jdbc.query("SELECT * FROM data_source_definitions ORDER BY display_name, id", this::source);
    }

    public DataSource get(UUID id) {
        return jdbc.query("SELECT * FROM data_source_definitions WHERE id = ?", this::source, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Data source", id));
    }

    DataSource getForUpdate(UUID id) {
        return jdbc.query("SELECT * FROM data_source_definitions WHERE id = ? FOR UPDATE", this::source, id).stream()
                .findFirst().orElseThrow(() -> OntologyException.notFound("Data source", id));
    }

    public Optional<DataSource> byName(String apiName) {
        return jdbc.query("SELECT * FROM data_source_definitions WHERE api_name = ?", this::source, apiName).stream().findFirst();
    }

    public Optional<DataSource> byTable(String table) {
        return jdbc.query("SELECT * FROM data_source_definitions WHERE source_table = ? AND is_active", this::source, table)
                .stream().findFirst();
    }

    void insert(DataSource s) {
        jdbc.update("""
                INSERT INTO data_source_definitions (id, api_name, display_name, connector_type, config, object_type_id,
                       column_mapping, link_mappings, sync_interval_cron, source_table, delete_missing, priority, is_active, next_run_at,
                       attribution, terms_url, expected_interval_hours, synthetic)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, s.id(), s.apiName(), s.displayName(), s.type().name(), s.config().toString(), s.objectTypeId(),
                mapper.writeValueAsString(s.columnMapping()), mapper.writeValueAsString(s.linkMappings()), s.cron(),
                s.sourceTable(), s.deleteMissing(), s.priority(), s.active(), time(s.nextRunAt()), s.terms().attribution(), s.terms().url(),
                s.terms().expectedIntervalHours(), s.synthetic());
    }

    void update(DataSource s) {
        jdbc.update("""
                UPDATE data_source_definitions SET display_name = ?, config = ?::jsonb, column_mapping = ?::jsonb,
                       link_mappings = ?::jsonb, sync_interval_cron = ?, source_table = ?, delete_missing = ?, priority = ?,
                       is_active = ?, next_run_at = ?, sync_cursor = ?, attribution = ?, terms_url = ?, expected_interval_hours = ?,
                       synthetic = ?, overdue_since = NULL WHERE id = ?
                """, s.displayName(), s.config().toString(), mapper.writeValueAsString(s.columnMapping()),
                mapper.writeValueAsString(s.linkMappings()), s.cron(), s.sourceTable(), s.deleteMissing(), s.priority(),
                s.active(), time(s.nextRunAt()), s.cursor(), s.terms().attribution(), s.terms().url(), s.terms().expectedIntervalHours(), s.synthetic(), s.id());
    }

    boolean hasValues(UUID id) {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM observations WHERE data_source_id = ?)", Boolean.class, id);
    }

    void delete(UUID id) {
        jdbc.update("DELETE FROM data_source_definitions WHERE id = ?", id);
    }

    /** Encrypts secrets that are still readable, or that an older key protects. */
    @Override
    public int reseal() {
        int changed = 0;
        for (DataSource source : all()) {
            var secrets = connectors.stream().filter(c -> c.type() == source.type()).findFirst().map(DataSourceConnector::secrets);
            if (secrets.isEmpty()) continue;
            ObjectNode sealed = secretFields.reseal(source.config(), secrets.get());
            if (sealed.equals(source.config())) continue;
            changed += jdbc.update("UPDATE data_source_definitions SET config = ?::jsonb WHERE id = ? AND config = ?::jsonb",
                    sealed.toString(), source.id(), source.config().toString());
        }
        return changed;
    }

    // Runs -----------------------------------------------------------------------------------------

    /** Makes the source due. Fails with DuplicateKeyException if a run is waiting already. */
    SyncRun queueRun(UUID sourceId, String requestedBy, SyncRun.Options options, Instant now) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sync_runs (id, data_source_id, status, requested_by, options) VALUES (?, ?, 'QUEUED', ?, ?::jsonb)",
                id, sourceId, requestedBy, mapper.writeValueAsString(options));
        jdbc.update("UPDATE data_source_definitions SET next_run_at = LEAST(COALESCE(next_run_at, ?), ?) WHERE id = ?",
                time(now), time(now), sourceId);
        return run(sourceId, id);
    }

    /** Starts the waiting run, or one for the schedule. Runs whose instance died are closed. */
    UUID startRun(UUID sourceId, Instant now) {
        jdbc.update("UPDATE sync_runs SET status = 'FAILED', finished_at = ?, error_message = 'The server stopped during this run' "
                + "WHERE data_source_id = ? AND status = 'RUNNING'", time(now), sourceId);
        List<UUID> queued = jdbc.queryForList("UPDATE sync_runs SET status = 'RUNNING', started_at = ? WHERE data_source_id = ? "
                + "AND status = 'QUEUED' RETURNING id", UUID.class, time(now), sourceId);
        if (!queued.isEmpty()) return queued.getFirst();
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sync_runs (id, data_source_id, status, started_at) VALUES (?, ?, 'RUNNING', ?)", id, sourceId, time(now));
        return id;
    }

    /** For records that are pushed: the caller works, not the scheduler. */
    UUID openRun(UUID sourceId, String requestedBy, Instant now) {
        jdbc.update("UPDATE sync_runs SET status = 'FAILED', finished_at = ?, error_message = 'Another run was started' "
                + "WHERE data_source_id = ? AND status = 'RUNNING'", time(now), sourceId);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sync_runs (id, data_source_id, status, requested_by, started_at) VALUES (?, ?, 'RUNNING', ?, ?)", id, sourceId, requestedBy, time(now));
        return id;
    }

    void addToRun(UUID run, int read, PushService.Totals t) {
        jdbc.update("""
                UPDATE sync_runs SET records_read = records_read + ?, created = created + ?, updated = updated + ?, unchanged = unchanged + ?,
                       deleted = deleted + ?, rejected = rejected + ? WHERE id = ?
                """, read, t.created, t.updated, t.unchanged, t.deleted, t.rejected, run);
    }

    public void addValuesToRun(UUID run, int read, ObservationStore.Written written, int rejected) {
        jdbc.update("""
                UPDATE sync_runs SET records_read = records_read + ?, created = created + ?, updated = updated + ?, unchanged = unchanged + ?,
                       rejected = rejected + ? WHERE id = ?
                """, read, written.created(), written.restated(), written.unchanged(), rejected, run);
    }

    /** A delivery without a run. Written at most once a minute, so that many small requests do not queue up. */
    public void delivered(UUID id) {
        jdbc.update("""
                UPDATE data_source_definitions SET last_synced_at = now(), overdue_since = NULL
                 WHERE id = ? AND (last_synced_at IS NULL OR last_synced_at < now() - interval '1 minute' OR overdue_since IS NOT NULL)
                """, id);
    }

    void addDeleted(UUID run, int count) {
        jdbc.update("UPDATE sync_runs SET deleted = deleted + ? WHERE id = ?", count, run);
    }

    SyncRun.Options options(UUID run) {
        return mapper.readValue(jdbc.queryForObject("SELECT options FROM sync_runs WHERE id = ?", String.class, run), SyncRun.Options.class);
    }

    void progress(UUID sourceId, UUID run, SyncTotals totals, Duration lease, Instant now) {
        jdbc.update("""
                UPDATE sync_runs SET records_read = ?, created = ?, updated = ?, unchanged = ?, deleted = ?, rejected = ? WHERE id = ?
                """, totals.read, totals.created, totals.updated, totals.unchanged, totals.deleted, totals.rejected, run);
        jdbc.update("UPDATE data_source_definitions SET running_until = ? WHERE id = ?", time(now.plus(lease)), sourceId);
    }

    void finishRun(UUID run, SyncRun.Status status, String error, Collection<String> ignoredColumns, Instant now) {
        jdbc.update("UPDATE sync_runs SET status = ?, error_message = left(?, 2000), ignored_columns = ?::jsonb, finished_at = ? WHERE id = ?",
                status.name(), error, mapper.writeValueAsString(ignoredColumns), time(now), run);
    }

    void releaseSource(UUID id, boolean failed, String cursor, Instant nextRunAt, Instant now) {
        jdbc.update("""
                UPDATE data_source_definitions SET running_until = NULL, sync_cursor = ?,
                       consecutive_failures = CASE WHEN ? THEN consecutive_failures + 1 ELSE 0 END,
                       last_synced_at = CASE WHEN ? THEN last_synced_at ELSE ? END,
                       overdue_since = CASE WHEN ? THEN overdue_since END,
                       next_run_at = CASE WHEN EXISTS (SELECT 1 FROM sync_runs WHERE data_source_id = ? AND status = 'QUEUED')
                                          THEN ? ELSE ? END
                 WHERE id = ?
                """, cursor, failed, failed, time(now), failed, id, time(now), time(nextRunAt), id);
    }

    public List<SyncRun> runs(UUID sourceId, int limit) {
        return jdbc.query("SELECT * FROM sync_runs WHERE data_source_id = ? ORDER BY created_at DESC LIMIT ?", this::run, sourceId,
                Math.clamp(limit, 1, 200));
    }

    public SyncRun run(UUID sourceId, UUID id) {
        return jdbc.query("SELECT * FROM sync_runs WHERE id = ? AND data_source_id = ?", this::run, id, sourceId).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Run", id));
    }

    // Records --------------------------------------------------------------------------------------

    void reject(DataSource source, UUID run, SourceRow row, List<Violation> reasons) {
        jdbc.update("""
                INSERT INTO rejected_records (object_type_id, data_source_id, run_id, external_id, record, reasons)
                VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, source.objectTypeId(), source.id(), run, vault.sealText(limit(StorableJson.clean(row.externalId()))),
                vault.sealDocument(StorableJson.clean(row.fields())).toString(), mapper.writeValueAsString(reasons));
    }

    private static String limit(String text) {
        return text == null || text.length() <= 500 ? text : text.substring(0, 500);
    }

    /** After a full load only its own rejections are of interest. */
    void clearRejected(UUID sourceId, UUID run) {
        jdbc.update("DELETE FROM rejected_records WHERE data_source_id = ? AND run_id IS DISTINCT FROM ?", sourceId, run);
    }

    public List<RejectedRecord> rejected(UUID sourceId, int limit) {
        return jdbc.query("SELECT * FROM rejected_records WHERE data_source_id = ? ORDER BY created_at DESC, id LIMIT ?", (rs, i) ->
                new RejectedRecord(rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class), vault.openText(rs.getString("external_id")),
                        vault.openDocument(rs.getString("record")), mapper.readValue(rs.getString("reasons"), new TypeReference<>() {}),
                        instant(rs, "created_at")), sourceId, Math.clamp(limit, 1, 500));
    }

    /** How many records the source delivered in the past, and how many of them it did not deliver in {@code run}. */
    int[] presence(UUID sourceId, UUID run, Instant startedAt) {
        return jdbc.queryForObject("""
                SELECT count(*), count(*) FILTER (WHERE last_seen_run IS DISTINCT FROM ? AND last_seen_at < ?)
                  FROM object_sources WHERE data_source_id = ?
                """, (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)}, run, time(startedAt), sourceId);
    }

    /** Time of the database, which also stamps the records. */
    Instant databaseTime() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    // Rows -----------------------------------------------------------------------------------------

    private DataSource source(ResultSet rs, int row) throws SQLException {
        return new DataSource(rs.getObject("id", UUID.class), rs.getString("api_name"), rs.getString("display_name"),
                ConnectorType.valueOf(rs.getString("connector_type")), (ObjectNode) mapper.readTree(rs.getString("config")),
                rs.getObject("object_type_id", UUID.class),
                mapper.readValue(rs.getString("column_mapping"), new TypeReference<>() {}),
                mapper.readValue(rs.getString("link_mappings"), new TypeReference<>() {}),
                rs.getString("sync_interval_cron"), rs.getString("source_table"), rs.getBoolean("delete_missing"), rs.getInt("priority"),
                rs.getBoolean("is_active"), rs.getString("sync_cursor"), instant(rs, "next_run_at"), instant(rs, "running_until"),
                rs.getInt("consecutive_failures"), instant(rs, "last_synced_at"), instant(rs, "created_at"),
                new DataSource.Terms(rs.getString("attribution"), rs.getString("terms_url"), rs.getObject("expected_interval_hours", Integer.class)),
                instant(rs, "overdue_since"), rs.getBoolean("synthetic"));
    }

    private SyncRun run(ResultSet rs, int row) throws SQLException {
        return new SyncRun(rs.getObject("id", UUID.class), rs.getObject("data_source_id", UUID.class),
                SyncRun.Status.valueOf(rs.getString("status")), rs.getString("requested_by"), rs.getInt("records_read"),
                rs.getInt("created"), rs.getInt("updated"), rs.getInt("unchanged"), rs.getInt("deleted"), rs.getInt("rejected"),
                mapper.readValue(rs.getString("ignored_columns"), new TypeReference<>() {}), rs.getString("error_message"),
                instant(rs, "created_at"), instant(rs, "started_at"), instant(rs, "finished_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
