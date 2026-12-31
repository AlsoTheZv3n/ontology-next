package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.connector.DataSourceConnector.Column;
import com.nexoai.ontology.core.connector.DataSourceConnector.Reference;
import com.nexoai.ontology.core.connector.DataSourceConnector.SourceSchema;
import com.nexoai.ontology.core.crypto.SecretFields;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.medical.MedicalData;
import com.nexoai.ontology.core.object.PlanLimits;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Manages data sources. Secrets are encrypted before they are stored and never leave this service in clear. */
@Service
@RequiredArgsConstructor
public class ConnectorService {

    /** Settings of a data source; in an update, null leaves a setting as it is. */
    public record Settings(String displayName, ObjectNode config, Map<String, ColumnMapping> columnMapping,
                           List<LinkMapping> linkMappings, String syncIntervalCron, String sourceTable, Boolean deleteMissing,
                           Integer priority, Boolean active, DataSource.Terms terms, Boolean synthetic) {}

    /** What a source contains, and links that its foreign keys suggest. */
    public record Inspection(List<Column> columns, List<Reference> references, List<LinkMapping> proposedLinks) {}

    /** Shortest time between two loads. */
    private static final long MIN_INTERVAL_SECONDS = 60;

    private final DataSourceStore store;
    private final ConnectorRegistry connectors;
    private final SchemaCatalog schema;
    private final PlanLimits limits;
    private final SecretFields secretFields;
    private final FileStorage files;
    private final JobQueue jobs;
    private final MedicalData medical;
    private final AuditEventService audit;
    private final Clock clock;

    @Transactional(readOnly = true)
    public List<DataSource> all() {
        return store.all().stream().map(this::masked).toList();
    }

    @Transactional(readOnly = true)
    public DataSource get(UUID id) {
        return masked(store.get(id));
    }

    @Transactional
    public DataSource create(String apiName, ConnectorType type, String objectType, Settings s) {
        limits.checkConnectors();
        // Otherwise each record names its type
        if (objectType == null && type.singleType()) throw ConnectorConfig.invalid("targetObjectType is required");
        TypeDefinition target = objectType == null ? null : schema.type(objectType);
        ObjectNode config = s.config() == null ? JsonNodeFactory.instance.objectNode() : s.config();
        check(type, config);
        DataSource source = new DataSource(UUID.randomUUID(), apiName, s.displayName() == null ? apiName : s.displayName(), type,
                secretFields.seal(config, secrets(type)), target == null ? null : target.id(), s.columnMapping() == null ? Map.of() : s.columnMapping(),
                s.linkMappings() == null ? List.of() : s.linkMappings(), blankToNull(s.syncIntervalCron()), blankToNull(s.sourceTable()),
                s.deleteMissing() == null || s.deleteMissing(), s.priority() == null ? 100 : s.priority(), s.active() == null || s.active(),
                null, null, null, 0, null, null, s.terms() == null ? DataSource.Terms.NONE : s.terms(), null, Boolean.TRUE.equals(s.synthetic()));
        checkMedical(source, target);
        source = scheduled(source);
        checkMappings(source, target);
        try {
            store.insert(source);
        } catch (DuplicateKeyException e) {
            throw duplicate(source);
        }
        moveFile(null, source);
        audit.record("CONFIG", "DATA_SOURCE_CREATED", "data_source", source.id(), Map.of("name", apiName, "type", type));
        return get(source.id());
    }

    @Transactional
    public DataSource update(UUID id, Settings s) {
        DataSource old = store.getForUpdate(id);
        ObjectNode config = old.config();
        String cursor = old.cursor();
        if (s.config() != null) {
            config = secretFields.sealChanged(s.config(), old.config(), secrets(old.type()));
            ObjectNode readable = secretFields.open(config, secrets(old.type()));
            check(old.type(), readable);
            requireSecretsForNewTarget(old, s.config(), readable);
            if (!secretFields.mask(config, secrets(old.type())).equals(secretFields.mask(old.config(), secrets(old.type())))) cursor = null;
        }
        if (s.columnMapping() != null && !s.columnMapping().equals(old.columnMapping())) cursor = null;
        if (s.linkMappings() != null && !s.linkMappings().equals(old.linkMappings())) cursor = null;
        DataSource changed = old.withConfig(config).withCursor(cursor);
        if (s.displayName() != null) changed = changed.withDisplayName(s.displayName());
        if (s.columnMapping() != null) changed = changed.withColumnMapping(s.columnMapping());
        if (s.linkMappings() != null) changed = changed.withLinkMappings(s.linkMappings());
        if (s.syncIntervalCron() != null) changed = changed.withCron(blankToNull(s.syncIntervalCron()));
        if (s.sourceTable() != null) changed = changed.withSourceTable(blankToNull(s.sourceTable()));
        if (s.deleteMissing() != null) changed = changed.withDeleteMissing(s.deleteMissing());
        if (s.priority() != null) changed = changed.withPriority(s.priority());
        if (s.active() != null) changed = changed.withActive(s.active());
        if (s.terms() != null) changed = changed.withTerms(merged(old.terms(), s.terms()));
        if (s.synthetic() != null) changed = changed.withSynthetic(s.synthetic());
        changed = scheduled(changed);
        TypeDefinition target = old.objectTypeId() == null ? null : schema.type(old.objectTypeId());
        if (changed.active()) checkMedical(changed, target);
        checkMappings(changed, target);
        try {
            store.update(changed);
        } catch (DuplicateKeyException e) {
            throw duplicate(changed);
        }
        moveFile(old, changed);
        audit.record("CONFIG", "DATA_SOURCE_CHANGED", "data_source", id, Map.of("name", old.apiName()));
        return get(id);
    }

    private static DataSource.Terms merged(DataSource.Terms old, DataSource.Terms change) {
        return new DataSource.Terms(change.attribution() == null ? old.attribution() : blankToNull(change.attribution()),
                change.url() == null ? old.url() : blankToNull(change.url()),
                change.expectedIntervalHours() == null ? old.expectedIntervalHours() : change.expectedIntervalHours());
    }

    /**
     * Queues the removal of everything a source delivered: values over time, links, and objects that no other
     * source has. It has to be switched off, so that nothing new arrives meanwhile.
     */
    @Transactional
    public void removeData(UUID id) {
        DataSource source = store.getForUpdate(id);
        requireIdle(source);
        if (source.active()) throw new OntologyException(ErrorCode.CONFLICT, "Switch the data source off first");
        jobs.enqueueOnce(RemoveDataJob.TYPE, id.toString(), Map.of("dataSourceId", id));
        audit.record("CONFIG", "DATA_SOURCE_DATA_REMOVED", "data_source", id, Map.of("name", source.apiName()));
    }

    /** The objects stay; only the connection to the source goes. */
    @Transactional
    public void delete(UUID id) {
        DataSource source = store.getForUpdate(id);
        requireIdle(source);
        if (store.hasValues(id)) {   // nobody could tell any more where they come from
            throw new OntologyException(ErrorCode.CONFLICT, "There are values over time from this source. Remove its data first.");
        }
        moveFile(source, null);
        store.delete(id);
        audit.record("CONFIG", "DATA_SOURCE_DELETED", "data_source", id, Map.of("name", source.apiName()));
    }

    /** Queues a load; {@link SyncScheduler} starts it within seconds. */
    @Transactional
    public SyncRun requestSync(UUID id, SyncRun.Options options) {
        DataSource source = store.getForUpdate(id);
        connectors.get(source.type());
        if (!source.active()) throw new OntologyException(ErrorCode.CONFLICT, "The data source is switched off");
        requireIdle(source);
        try {
            return store.queueRun(id, TenantContext.getCurrentUser(), options, clock.instant().truncatedTo(ChronoUnit.MILLIS));
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "A load is waiting already");
        }
    }

    public String test(UUID id) {
        DataSource source = store.get(id);
        return connectors.get(source.type()).test(open(source));
    }

    public Inspection inspect(UUID id) {
        DataSource source = store.get(id);
        return inspect(source.type(), open(source), source);
    }

    /** For a data source that does not exist yet. */
    public Inspection inspect(ConnectorType type, ObjectNode config) {
        check(type, config);
        return inspect(type, new ConnectorConfig(config), null);
    }

    private Inspection inspect(ConnectorType type, ConnectorConfig config, DataSource source) {
        SourceSchema found = connectors.get(type).inspect(config);
        return new Inspection(found.columns(), found.references(), source == null ? List.of() : proposals(source, found.references()));
    }

    /** A foreign key becomes a link when the referenced table is loaded by a source of the same database. */
    private List<LinkMapping> proposals(DataSource source, List<Reference> references) {
        List<LinkMapping> proposals = new ArrayList<>();
        DataSourceConnector connector = connectors.get(source.type());
        String server = connector.target(open(source));
        for (Reference reference : references) {
            for (DataSource other : store.all()) {
                if (other.type() != source.type()) continue;
                ConnectorConfig config = open(other);
                if (!Objects.equals(config.text("table"), reference.table()) && !Objects.equals("public." + config.text("table"), reference.table())) continue;
                if (!config.names("idColumn").equals(List.of(reference.referencedColumn())) || !server.equals(connector.target(config))) continue;
                for (LinkDefinition link : schema.links()) {
                    boolean outgoing = link.sourceTypeId().equals(source.objectTypeId()) && link.targetTypeId().equals(other.objectTypeId());
                    boolean incoming = link.targetTypeId().equals(source.objectTypeId()) && link.sourceTypeId().equals(other.objectTypeId());
                    if (outgoing || incoming) proposals.add(new LinkMapping(reference.column(), link.name(), other.apiName(), outgoing ? null : true, null));
                }
            }
        }
        return proposals;
    }

    // Checks ---------------------------------------------------------------------------------------

    private void check(ConnectorType type, ObjectNode config) {
        if (type.fetched()) connectors.get(type).validate(new ConnectorConfig(config));
        else if (type == ConnectorType.CDC && new ConnectorConfig(config).names("idColumn").isEmpty()) {
            throw ConnectorConfig.invalid("idColumn is required");
        }
    }

    private void checkMedical(DataSource source, TypeDefinition target) {
        if (source.type() == ConnectorType.FHIR || target != null && target.clinical()) medical.checkSource(source.synthetic());
    }

    private void checkMappings(DataSource source, TypeDefinition type) {
        if (!source.type().singleType()) {
            if (!source.columnMapping().isEmpty() || !source.linkMappings().isEmpty()) throw ConnectorConfig.invalid("A source of type " + source.type() + " has no mapping");
            return;
        }
        source.columnMapping().forEach((column, mapping) -> {
            if (type.property(mapping.property()).isEmpty()) {
                throw ConnectorConfig.invalid("Column " + column + " is mapped to " + mapping.property() + ", which is not a property of " + type.name());
            }
            RecordMapper.check(mapping);
        });
        for (LinkMapping mapping : source.linkMappings()) {
            if (mapping.field() == null || mapping.linkType() == null) throw ConnectorConfig.invalid("A link mapping needs field and linkType");
            LinkDefinition link = schema.link(mapping.linkType());
            boolean incoming = RecordWriter.incoming(link, mapping, type);
            UUID otherType = incoming ? link.sourceTypeId() : link.targetTypeId();
            UUID delivered = mapping.dataSource() == null ? type.id() : store.byName(mapping.dataSource())
                    .orElseThrow(() -> OntologyException.notFound("Data source", mapping.dataSource())).objectTypeId();
            if (!otherType.equals(delivered)) {
                throw ConnectorConfig.invalid("The link type " + link.name() + " needs a data source for " + (incoming ? link.sourceType() : link.targetType()));
            }
        }
        if (source.type() == ConnectorType.CDC && source.sourceTable() == null) throw ConnectorConfig.invalid("sourceTable is required");
    }

    private DataSource scheduled(DataSource s) {
        Instant next = null;
        if (s.cron() != null) {
            if (!s.type().fetched()) throw ConnectorConfig.invalid("A source of type " + s.type() + " has no schedule");
            next = checkedCron(s.cron()).next(clock.instant().atOffset(ZoneOffset.UTC)).toInstant();
        }
        return s.withNextRunAt(next);
    }

    private CronExpression checkedCron(String text) {
        CronExpression cron;
        try {
            cron = CronExpression.parse(text);
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("Not a valid schedule. Example for every hour: 0 0 * * * *");
        }
        var time = clock.instant().atOffset(ZoneOffset.UTC);
        for (int i = 0; i < 5; i++) {
            var next = cron.next(time);
            if (next == null) throw ConnectorConfig.invalid("The schedule never becomes due");
            if (i > 0 && ChronoUnit.SECONDS.between(time, next) < MIN_INTERVAL_SECONDS) {
                throw ConnectorConfig.invalid("A source can be loaded once a minute at most");
            }
            time = next;
        }
        return cron;
    }

    /** Otherwise someone who cannot read a password could have it sent to a server of their own. */
    private void requireSecretsForNewTarget(DataSource old, ObjectNode entered, ObjectNode readable) {
        if (!old.type().fetched()) return;
        DataSourceConnector connector = connectors.get(old.type());
        if (!connector.target(open(old)).equals(connector.target(new ConnectorConfig(readable)))
                && secretFields.keepsSecret(entered, old.config(), connector.secrets())) {
            throw ConnectorConfig.invalid("The address changed. Enter the secrets again.");
        }
    }

    private void requireIdle(DataSource source) {
        if (source.runningUntil() != null && source.runningUntil().isAfter(clock.instant())) {
            throw new OntologyException(ErrorCode.CONFLICT, "The data source is being loaded");
        }
    }

    /** A file is kept as long as a source uses it. */
    private void moveFile(DataSource before, DataSource after) {
        String old = file(before), current = file(after);
        if (Objects.equals(old, current)) return;
        if (current != null) files.retain(UUID.fromString(current));
        if (old != null) files.release(UUID.fromString(old));
    }

    private static String file(DataSource source) {
        return source == null || source.type() != ConnectorType.CSV ? null : new ConnectorConfig(source.config()).text("fileId");
    }

    // ----------------------------------------------------------------------------------------------

    private ConnectorConfig open(DataSource source) {
        return new ConnectorConfig(secretFields.open(source.config(), secrets(source.type())));
    }

    private DataSource masked(DataSource s) {
        return s.withConfig(secretFields.mask(s.config(), secrets(s.type())));
    }

    private Set<String> secrets(ConnectorType type) {
        return type.fetched() ? connectors.get(type).secrets() : Set.of();
    }

    private static OntologyException duplicate(DataSource source) {
        return new OntologyException(ErrorCode.CONFLICT, "There is already a data source with the name " + source.apiName()
                + (source.sourceTable() == null ? "" : " or for the table " + source.sourceTable()));
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }
}
