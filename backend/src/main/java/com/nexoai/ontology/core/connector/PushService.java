package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.json.StorableJson;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.LinkService.ExternalRef;
import com.nexoai.ontology.core.object.LinkService.Reference;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Takes records that another system sends: objects of any type with their links, named by the ids they have
 * there. Sending the same records again changes nothing.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PushService {

    /**
     * @param properties null leaves the properties as they are, for example to add links only
     * @param deleted    the object no longer exists at the source
     */
    public record Item(String objectType, String externalId, JsonNode properties, List<ItemLink> links, boolean deleted) {}

    /**
     * @param targetType   may be left out; if given, it has to be the one of the link type
     * @param targetSource name of the data source that delivers the other object; null for the same one
     * @param incoming     the other object is the source of the link
     */
    public record ItemLink(String linkType, String targetType, String targetExternalId, String targetSource, boolean incoming, JsonNode properties) {}

    /**
     * @param source       name of a data source of type PUSH, or null for ids that belong to no source
     * @param run          started with {@link #startRun}; may be null
     * @param replaceLinks for each link type that an item mentions, its links become the only ones from this source
     */
    public record Options(String source, UUID run, boolean replaceLinks) {}

    /** {@code index} counts from the beginning of the request. */
    public record Rejected(int index, String objectType, String externalId, List<Violation> reasons) {}

    private record PlannedLink(LinkDefinition type, boolean incoming, Reference other) {}

    private record Entry(int index, Item item, List<PlannedLink> links) {}

    /** Sums over all portions of a request. */
    public static final class Totals {
        private static final int MAX_REPORTED = 1_000;
        public int created, updated, unchanged, deleted, changedLinks, waitingLinks, rejected;
        /** The first ones; {@link #rejected} counts all. */
        public final List<Rejected> rejections = new ArrayList<>();

        void reject(Rejected r) {
            rejected++;
            if (rejections.size() < MAX_REPORTED) rejections.add(r);
        }

        void add(Totals other) {
            created += other.created;
            updated += other.updated;
            unchanged += other.unchanged;
            deleted += other.deleted;
            changedLinks += other.changedLinks;
            waitingLinks += other.waitingLinks;
            other.rejections.forEach(this::reject);
        }
    }

    private final DataSourceStore sources;
    private final ObjectWriter writer;
    private final LinkService links;
    private final SchemaCatalog schema;
    private final MissingObjects missing;
    private final NotificationService notifications;
    private final PlatformTransactionManager transactions;
    private final Clock clock;

    /** Finds the source and checks that it takes records. Null for null. */
    public DataSource source(String name, UUID run) {
        if (name == null) {
            if (run != null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A run needs a source");
            return null;
        }
        DataSource source = pushSource(sources.byName(name).orElseThrow(() -> OntologyException.notFound("Data source", name)));
        if (run != null && sources.run(source.id(), run).status() != SyncRun.Status.RUNNING) {
            throw new OntologyException(ErrorCode.CONFLICT, "The run is finished");
        }
        return source;
    }

    /** Writes a portion of items in one transaction. If that fails as a whole, the items are written one by one. */
    public void write(DataSource source, List<Item> items, int offset, Options options, Totals totals) {
        List<Entry> entries = new ArrayList<>();
        Map<String, LinkDefinition> linkTypes = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            List<Violation> problems = new ArrayList<>();
            List<PlannedLink> planned = plan(items.get(i), source, linkTypes, problems);
            if (problems.isEmpty()) entries.add(new Entry(offset + i, items.get(i), planned));
            else totals.reject(rejected(offset + i, items.get(i), problems));
        }
        try {
            Totals portion = new TransactionTemplate(transactions).execute(status -> store(source, entries, options));
            totals.add(portion);
        } catch (DataAccessException | OntologyException e) {
            if (e instanceof OntologyException expected && expected.code() == ErrorCode.LIMIT_EXCEEDED) throw expected;
            if (e instanceof DataAccessResourceFailureException) throw e;   // the database is gone, not an item wrong
            if (entries.size() > 1) {
                log.warn("A portion of {} pushed items failed and is written item by item: {}", entries.size(), e.toString());
                entries.forEach(entry -> write(source, List.of(entry.item()), entry.index(), options, totals));
            } else {
                entries.forEach(entry -> totals.reject(rejected(entry.index(), entry.item(),
                        List.of(new Violation("", e instanceof OntologyException ? e.getMessage() : "The item could not be stored")))));
            }
        }
    }

    private List<PlannedLink> plan(Item item, DataSource source, Map<String, LinkDefinition> known, List<Violation> problems) {
        if (item.externalId() == null || item.externalId().isBlank()) problems.add(new Violation("externalId", "is required"));
        if (item.objectType() == null || item.objectType().isBlank()) problems.add(new Violation("objectType", "is required"));
        List<PlannedLink> planned = new ArrayList<>();
        List<ItemLink> wanted = item.links() == null ? List.of() : item.links();
        for (int i = 0; i < wanted.size() && problems.isEmpty(); i++) {
            ItemLink link = wanted.get(i);
            String field = "links[" + i + "]";
            if (link == null || link.linkType() == null || link.targetExternalId() == null || link.targetExternalId().isBlank()) {
                problems.add(new Violation(field, "needs linkType and targetExternalId"));
                continue;
            }
            try {
                LinkDefinition type = known.computeIfAbsent(link.linkType(), schema::link);
                String own = link.incoming() ? type.targetType() : type.sourceType(), other = link.incoming() ? type.sourceType() : type.targetType();
                if (!own.equals(item.objectType()) || link.targetType() != null && !link.targetType().equals(other)) {
                    problems.add(new Violation(field, type.name() + " leads from " + type.sourceType() + " to " + type.targetType()));
                    continue;
                }
                PropertyValidator.Result properties = links.check(type, null, link.properties() == null || link.properties().isNull()
                        ? JsonNodeFactory.instance.objectNode() : link.properties());
                properties.violations().forEach(v -> problems.add(new Violation(field + "." + v.field(), v.message())));
                UUID otherSource = link.targetSource() == null ? source == null ? null : source.id()
                        : sources.byName(link.targetSource()).orElseThrow(() -> OntologyException.notFound("Data source", link.targetSource())).id();
                planned.add(new PlannedLink(type, link.incoming(), new Reference(new ExternalRef(otherSource, link.targetExternalId()), properties.properties())));
            } catch (OntologyException e) {
                problems.add(new Violation(field, e.getMessage()));
            }
        }
        return planned;
    }

    private Totals store(DataSource source, List<Entry> entries, Options options) {
        Totals totals = new Totals();
        UUID sourceId = source == null ? null : source.id();
        ChangeSource origin = source == null ? ChangeSource.USER : ChangeSource.connector(source.id(), source.apiName());
        Map<Entry, UUID> ids = new LinkedHashMap<>();
        entries.stream().collect(Collectors.groupingBy(e -> e.item().objectType(), LinkedHashMap::new, Collectors.toList())).forEach((typeName, group) -> {
            var found = schema.findType(typeName);
            if (found.isEmpty()) {
                group.forEach(e -> totals.reject(rejected(e.index(), e.item(), List.of(new Violation("objectType", "There is no object type " + typeName)))));
                return;
            }
            TypeDefinition type = found.get();
            group.stream().filter(e -> e.item().deleted()).forEach(e -> {
                if (writer.deleteFromSource(sourceId, type.id(), e.item().externalId(), origin)) totals.deleted++;
                else totals.unchanged++;
            });
            linkOnly(type, sourceId, group.stream().filter(e -> !e.item().deleted() && nothing(e.item().properties())).toList(), ids, totals);
            List<Entry> records = group.stream().filter(e -> !e.item().deleted() && !nothing(e.item().properties())).toList();
            if (records.isEmpty()) return;
            ObjectWriter.UpsertResult result = writer.upsertAll(type, sourceId, records.stream()
                    .map(e -> new SourceRecord(e.item().externalId(), StorableJson.clean(e.item().properties()))).toList(), options.run(), false, origin);
            totals.created += result.created();
            totals.updated += result.updated();
            totals.unchanged += result.unchanged();
            result.rejected().forEach(r -> totals.reject(rejected(records.get(r.index()).index(), records.get(r.index()).item(), r.reasons())));
            for (int i = 0; i < records.size(); i++) if (result.ids().get(i) != null) ids.put(records.get(i), result.ids().get(i));
        });
        record Kind(LinkDefinition type, boolean incoming) {}
        Map<Kind, Map<UUID, List<Reference>>> wanted = new LinkedHashMap<>();
        ids.forEach((entry, id) -> entry.links().forEach(l -> wanted.computeIfAbsent(new Kind(l.type(), l.incoming()), k -> new LinkedHashMap<>())
                .computeIfAbsent(id, k -> new ArrayList<>()).add(l.other())));
        wanted.forEach((kind, references) -> {
            LinkService.Linked linked = links.write(kind.type(), kind.incoming(), references, options.replaceLinks(), sourceId, origin);
            totals.changedLinks += linked.changed();
            totals.waitingLinks += linked.waiting();
        });
        if (options.run() != null) sources.addToRun(options.run(), entries.size(), totals);
        else if (sourceId != null) sources.delivered(sourceId);
        return totals;
    }

    private void linkOnly(TypeDefinition type, UUID sourceId, List<Entry> entries, Map<Entry, UUID> ids, Totals totals) {
        if (entries.isEmpty()) return;
        Set<ExternalRef> refs = entries.stream().map(e -> new ExternalRef(sourceId, e.item().externalId())).collect(Collectors.toSet());
        Map<ExternalRef, UUID> known = links.find(type.id(), refs);
        for (Entry e : entries) {
            UUID id = known.get(new ExternalRef(sourceId, e.item().externalId()));
            if (id == null) {
                totals.reject(rejected(e.index(), e.item(), List.of(new Violation("properties", "are required for an object that does not exist yet"))));
            } else {
                ids.put(e, id);
                totals.unchanged++;
            }
        }
    }

    private static boolean nothing(JsonNode node) {
        return node == null || node.isNull();
    }

    private static Rejected rejected(int index, Item item, List<Violation> reasons) {
        return new Rejected(index, item.objectType(), item.externalId(), reasons);
    }

    // Runs -------------------------------------------------------------------------------------------

    /** Starts a run that groups several requests. A run that is still open is closed as failed. */
    @Transactional
    public SyncRun startRun(UUID sourceId) {
        pushSource(sources.getForUpdate(sourceId));
        return sources.run(sourceId, sources.openRun(sourceId, TenantContext.getCurrentUser(), sources.databaseTime()));
    }

    /**
     * @param error    why the run failed; null if it did not
     * @param complete the run contained every object the source has, so the others can be deleted
     */
    @Transactional
    public SyncRun finishRun(UUID sourceId, UUID runId, String error, boolean complete, boolean allowMassDelete) {
        DataSource source = pushSource(sources.getForUpdate(sourceId));
        SyncRun run = sources.run(sourceId, runId);
        if (run.status() != SyncRun.Status.RUNNING) throw new OntologyException(ErrorCode.CONFLICT, "The run is finished");
        String warning = null;
        if (error == null && complete && source.deleteMissing()) {
            warning = missing.delete(source, runId, run.startedAt(), allowMassDelete, ChangeSource.connector(source.id(), source.apiName()),
                    count -> sources.addDeleted(runId, count));
        }
        SyncRun.Status status = error != null ? SyncRun.Status.FAILED : warning != null || run.rejected() > 0 ? SyncRun.Status.PARTIAL : SyncRun.Status.SUCCESS;
        sources.finishRun(runId, status, error != null ? error : warning, List.of(), clock.instant());
        sources.releaseSource(sourceId, error != null, null, null, clock.instant());
        if (error != null && source.consecutiveFailures() == 0) {   // the first one after a success
            notifications.notifyHolders(Permission.CONNECTORS_MANAGE, null, EventType.SYNC_FAILED, Map.of("source", source.displayName(), "error", error),
                    "/connectors/" + sourceId, "sync:" + sourceId);
        }
        return sources.run(sourceId, runId);
    }

    private static DataSource pushSource(DataSource source) {
        if (source.type() != ConnectorType.PUSH) throw new OntologyException(ErrorCode.CONFLICT, "The data source " + source.apiName() + " is loaded by the platform itself");
        if (!source.active()) throw new OntologyException(ErrorCode.CONFLICT, "The data source " + source.apiName() + " is switched off");
        return source;
    }
}
