package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.billing.UsageMeteringService;
import com.nexoai.ontology.core.crypto.SecretFields;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Loads one data source that was claimed by {@link SyncScheduler}. */
@Component
@Slf4j
class SyncRunner {

    static final Duration LEASE = Duration.ofMinutes(15);
    /** A full load that would delete more objects than this, and more than half of them, deletes nothing. */
    private static final int HARMLESS_DELETIONS = 10;
    private static final int DELETE_CHUNK = 500;

    private final ConnectorRegistry connectors;
    private final DataSourceStore store;
    private final RecordWriter writer;
    private final ObjectWriter objects;
    private final SchemaCatalog schema;
    private final SecretFields secrets;
    private final UsageMeteringService usage;
    private final NotificationService notifications;
    private final MeterRegistry meters;
    private final Clock clock;
    private final int batchSize;
    private final int maxRecords;

    SyncRunner(ConnectorRegistry connectors, DataSourceStore store, RecordWriter writer, ObjectWriter objects, SchemaCatalog schema,
               SecretFields secrets, UsageMeteringService usage, NotificationService notifications, MeterRegistry meters, Clock clock,
               @Value("${nexo.sync.batch-size:500}") int batchSize, @Value("${nexo.sync.max-records:1000000}") int maxRecords) {
        this.connectors = connectors;
        this.store = store;
        this.writer = writer;
        this.objects = objects;
        this.schema = schema;
        this.secrets = secrets;
        this.usage = usage;
        this.notifications = notifications;
        this.meters = meters;
        this.clock = clock;
        this.batchSize = batchSize;
        this.maxRecords = maxRecords;
    }

    /** Never throws: the outcome is stored with the run. */
    void run(UUID sourceId) {
        DataSource source = store.get(sourceId);
        UUID run = store.startRun(sourceId, clock.instant());
        SyncTotals totals = new SyncTotals();
        Load load = new Load(source, run, totals);
        String cursor = source.cursor();
        SyncRun.Status status;
        String error = null;
        try {
            cursor = load.execute(store.options(run));
            error = load.warning;
            status = totals.rejected > 0 || error != null ? SyncRun.Status.PARTIAL : SyncRun.Status.SUCCESS;
        } catch (OntologyException e) {
            status = SyncRun.Status.FAILED;
            error = e.getMessage();
        } catch (RuntimeException e) {
            log.error("Load {} of data source {} failed", run, sourceId, e);
            status = SyncRun.Status.FAILED;
            error = "Unexpected error. The log of the server has details for run " + run + ".";
        }
        Instant now = clock.instant();
        boolean failed = status == SyncRun.Status.FAILED;
        store.progress(sourceId, run, totals, LEASE, now);
        store.finishRun(run, status, error, load.ignored, now);
        store.releaseSource(sourceId, failed, cursor, next(source, failed, now), now);
        if (failed && source.consecutiveFailures() == 0) {   // the first one after a success
            notifications.notifyHolders(Permission.CONNECTORS_MANAGE, null, EventType.SYNC_FAILED, Map.of("source", source.displayName(), "error", error),
                    "/connectors/" + sourceId, "sync:" + sourceId);
        }
        meters.counter("nexo.sync.runs", "type", source.type().name(), "status", status.name()).increment();
        meters.counter("nexo.sync.records", "type", source.type().name()).increment(totals.read);
        log.info("Load {} of data source {}: {}, read {}, created {}, updated {}, deleted {}, rejected {}", run, sourceId, status,
                totals.read, totals.created, totals.updated, totals.deleted, totals.rejected);
    }

    /** After failures the pause doubles from one minute up to six hours, unless the schedule pauses longer. */
    static Instant next(DataSource source, boolean failed, Instant now) {
        if (source.cron() == null) return null;
        Instant regular = CronExpression.parse(source.cron()).next(now.atOffset(ZoneOffset.UTC)).toInstant();
        if (!failed) return regular;
        Instant earliest = now.plus(Duration.ofMinutes(Math.min(360, 1L << Math.min(source.consecutiveFailures(), 9))));
        return regular.isAfter(earliest) ? regular : earliest;
    }

    private final class Load implements DataSourceConnector.Sink {
        final DataSource source;
        final UUID run;
        final SyncTotals totals;
        final ChangeSource origin;
        final Set<String> ignored = new TreeSet<>();
        final List<SourceRow> batch = new ArrayList<>();
        final Set<String> batchIds = new HashSet<>();
        TypeDefinition type;
        List<String> idFields;
        String warning;
        Instant startedAt;

        Load(DataSource source, UUID run, SyncTotals totals) {
            this.source = source;
            this.run = run;
            this.totals = totals;
            this.origin = ChangeSource.connector(source.id(), source.apiName());
        }

        /** Returns the cursor for the next load. */
        String execute(SyncRun.Options options) {
            usage.checkLimit(TenantContext.getTenantId(), "SYNC_RUN");
            usage.record("SYNC_RUN", source.id());
            DataSourceConnector connector = connectors.get(source.type());
            ConnectorConfig config = new ConnectorConfig(secrets.open(source.config(), connector.secrets()));
            connector.validate(config);
            type = schema.type(source.objectTypeId());
            idFields = config.names(source.type() == ConnectorType.REST_API ? "idField" : "idColumn");
            startedAt = store.databaseTime();
            var fetched = connector.fetch(config, options.full() ? null : source.cursor(), this);
            flush();
            if (fetched.complete()) {
                store.clearRejected(source.id(), run);
                if (source.deleteMissing()) deleteMissing(options);
            }
            return fetched.cursor();
        }

        @Override
        public void accept(SourceRow row) {
            count();
            if (row.externalId() != null && !batchIds.add(row.externalId())) {   // delivered twice, for example across pages
                flush();
                batchIds.add(row.externalId());
            }
            batch.add(row);
            if (batch.size() >= batchSize) flush();
        }

        @Override
        public void reject(SourceRow row, String reason) {
            count();
            totals.rejected++;
            store.reject(source, run, row, List.of(new Violation("", reason)));
        }

        private void count() {
            if (++totals.read > maxRecords) {
                throw new ConnectorException("The source has more than " + maxRecords + " records. Restrict the query or load it in parts.");
            }
        }

        private void flush() {
            if (batch.isEmpty()) return;
            for (SourceRow row : batch) ignored.addAll(RecordMapper.ignored(row.fields(), source, type, idFields));
            RecordWriter.Outcome outcome = writer.write(source, batch, run, origin);
            totals.created += outcome.created();
            totals.updated += outcome.updated();
            totals.unchanged += outcome.unchanged();
            totals.rejected += outcome.rejected().size();
            outcome.rejected().forEach(r -> store.reject(source, run, r.row(), r.reasons()));
            store.progress(source.id(), run, totals, LEASE, clock.instant());
            batch.clear();
            batchIds.clear();
        }

        private void deleteMissing(SyncRun.Options options) {
            int[] presence = store.presence(source.id(), run, startedAt);
            int known = presence[0], missing = presence[1];
            if (missing > HARMLESS_DELETIONS && missing * 2L > known && !options.allowMassDelete()) {
                warning = missing + " of " + known + " objects were missing in this load. They were not deleted, because a faulty source "
                        + "looks the same. Start the load with allowMassDelete if this is right.";
                return;
            }
            int deleted;
            do {
                deleted = objects.deleteMissing(source.id(), source.objectTypeId(), run, startedAt, DELETE_CHUNK, origin);
                totals.deleted += deleted;
                store.progress(source.id(), run, totals, LEASE, clock.instant());
            } while (deleted == DELETE_CHUNK);
        }
    }
}
