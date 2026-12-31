package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.action.ActionEngine;
import com.nexoai.ontology.core.action.ActionRecord;
import com.nexoai.ontology.core.action.ActionType;
import com.nexoai.ontology.core.cohort.CohortDefinition;
import com.nexoai.ontology.core.cohort.CohortQuery;
import com.nexoai.ontology.core.collab.CollaborationService;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.entityresolution.ResolutionService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.lineage.LineageService;
import com.nexoai.ontology.core.ml.SemanticSearchService;
import com.nexoai.ontology.core.object.ObjectLabel;
import com.nexoai.ontology.core.object.ObjectQuery;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQueryService;
import com.nexoai.ontology.core.object.ObjectQueryService.Aggregation;
import com.nexoai.ontology.core.object.ObjectQueryService.Direction;
import com.nexoai.ontology.core.object.ObjectQueryService.Graph;
import com.nexoai.ontology.core.object.ObjectQueryService.Group;
import com.nexoai.ontology.core.object.ObjectQueryService.Neighbour;
import com.nexoai.ontology.core.object.ObjectQueryService.Page;
import com.nexoai.ontology.core.object.ObjectQueryService.Reached;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.Observation;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import com.nexoai.ontology.core.observation.Screener;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.versioning.ObjectHistoryService;
import com.nexoai.ontology.core.workflow.WorkflowRun;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The only way on which data of objects leaves the application: for REST, GraphQL and the agent. Every method applies the data
 * profile of the reader ({@link Access}) and records the access ({@link AccessLog}) before it returns. {@code ArchitectureTest} keeps
 * controllers, resolvers and tools of the agent away from the services behind it.
 *
 * Not transactional: the data is read first, and the record of it is written afterwards in a transaction of its own.
 */
@Service
@RequiredArgsConstructor
public class ObjectReader {

    private final AccessPolicy policy;
    private final AccessLog log;
    private final ObjectStore objects;
    private final ObjectQueryService queries;
    private final SemanticSearchService semantic;
    private final ObjectHistoryService histories;
    private final LineageService lineages;
    private final ObservationService observations;
    private final MetricCatalog metrics;
    private final Screener screener;
    private final CohortQuery cohorts;
    private final ResolutionService duplicates;
    private final CollaborationService collaboration;
    private final ActionEngine actions;
    private final SchemaCatalog schema;

    // Single objects -----------------------------------------------------------------------------------

    public OntologyObject get(UUID id) {
        return shown("object", objects.get(id));
    }

    public OntologyObject byExternalId(String objectType, UUID dataSourceId, String externalId) {
        return shown("object", objects.byExternalId(schema.type(objectType).id(), dataSourceId, externalId)
                .orElseThrow(() -> OntologyException.notFound(objectType, "with this id at the source")));
    }

    /** Also for an object that a caller gets back after changing it. */
    public OntologyObject shown(String operation, OntologyObject object) {
        Access access = policy.current();
        requireVisible(access, object.getId());
        log.objects(access, operation, List.of(object), null);
        return access.show(object);
    }

    public List<ObjectHistoryService.Entry> history(UUID id, int limit) {
        Access access = policy.current();
        UUID type = requireVisible(access, id);
        List<ObjectHistoryService.Entry> entries = histories.history(id, limit).stream().map(e -> new ObjectHistoryService.Entry(e.id(), e.operation(), e.version(), e.schemaVersion(),
                access.show(type, e.properties()), e.validFrom(), e.validTo(), e.changeSource(), e.changedBy())).toList();
        log.about(access, "history", type, List.of(id), entries.size(), null);
        return entries;
    }

    public Optional<OntologyObject> asOf(UUID id, Instant at) {
        return histories.asOf(id, at).map(o -> shown("history", o));
    }

    public ObjectHistoryService.Difference difference(UUID id, Instant from, Instant to) {
        Access access = policy.current();
        UUID type = requireVisible(access, id);
        ObjectHistoryService.Difference all = histories.difference(id, from, to);
        log.about(access, "history", type, List.of(id), 1, null);
        return access.full() ? all : new ObjectHistoryService.Difference(visibleNames(access, type, all.added()), visibleNames(access, type, all.removed()), visibleNames(access, type, all.changed()));
    }

    private static ObjectNode visibleNames(Access access, UUID type, ObjectNode byProperty) {
        return byProperty.deepCopy().retain(byProperty.propertyNames().stream().filter(p -> access.showsProperty(type, p)).toList());
    }

    public List<LineageService.Entry> lineage(UUID id, String property) {
        Access access = policy.current();
        UUID type = requireVisible(access, id);
        List<LineageService.Entry> entries = lineages.of(id, property).stream().filter(e -> access.showsProperty(type, e.property())).toList();
        log.about(access, "lineage", type, List.of(id), entries.size(), property);
        return entries;
    }

    /** Comments can say anything, so they are for those who may see everything about the object. */
    public List<CollaborationService.Comment> comments(UUID id) {
        Access access = policy.current();
        UUID type = requireVisible(access, id);
        if (!access.sees(type, Sensitivity.IDENTIFYING) || !access.sees(type, Sensitivity.CLINICAL)) return List.of();
        List<CollaborationService.Comment> comments = collaboration.comments(id);
        log.about(access, "comments", type, List.of(id), comments.size(), null);
        return comments;
    }

    /** Works for objects that were deleted or merged as well. Returns the type. */
    private UUID requireVisible(Access access, UUID id) {
        UUID type = histories.typeOf(id).orElseThrow(() -> OntologyException.notFound("Object", id));
        if (!access.full() && (!access.sees(type) || queries.visible(List.of(id), access.rows()).isEmpty())) throw OntologyException.notFound("Object", id);
        return type;
    }

    /** Fails with 404 if the current user may not see the object. */
    public void requireVisible(UUID id) {
        requireVisible(policy.current(), id);
    }

    // Many objects -------------------------------------------------------------------------------------

    private TypeDefinition visibleType(Access access, String objectType) {
        TypeDefinition type = schema.type(objectType);
        access.requireType(type);
        return type;
    }

    public Page search(ObjectQuery query) {
        Access access = policy.current();
        TypeDefinition type = visibleType(access, query.objectType());
        access.requireVisible(type, query.filters());
        if (query.sort() != null) access.requireVisible(type, query.sort().property());
        Page page = queries.search(query, access.rows());
        log.search(access, "search", type.id(), page.items().stream().map(OntologyObject::getId).toList(), page.items().size(), criteria(query.filters()));
        return new Page(page.items().stream().map(access::show).toList(), page.cursor());
    }

    public long count(String objectType, List<Filter> filters) {
        Access access = policy.current();
        TypeDefinition type = visibleType(access, objectType);
        access.requireVisible(type, filters);
        long count = queries.count(objectType, filters, access.rows());
        log.types(access, "count", List.of(type.id()), count, criteria(filters));
        return count;
    }

    public List<Group> aggregate(String objectType, Aggregation operation, String property, String groupBy, List<Filter> filters) {
        Access access = policy.current();
        TypeDefinition type = visibleType(access, objectType);
        access.requireVisible(type, filters);
        access.requireVisible(type, property);
        access.requireVisible(type, groupBy);
        List<Group> groups = queries.aggregate(objectType, operation, property, groupBy, filters, access.rows());
        log.types(access, "aggregate", List.of(type.id()), groups.size(),
                operation + (property == null ? "" : " of " + property) + (groupBy == null ? "" : " by " + groupBy) + (filters == null || filters.isEmpty() ? "" : " where " + criteria(filters)));
        return groups;
    }

    /** The meaning of an object is computed from its clinical values as well, so the order of the results would tell something about them. */
    public List<SemanticSearchService.Hit> similar(String query, String objectType, int limit, double minSimilarity) {
        Access access = policy.current();
        TypeDefinition type = visibleType(access, objectType);
        if (type.clinical()) access.requireClass(type, Sensitivity.CLINICAL, "which " + objectType + " is similar to a text");
        List<SemanticSearchService.Hit> hits = semantic.search(query, objectType, limit, minSimilarity, access.rows());
        // The question can name a person, so it is not repeated here
        log.search(access, "similar", type.id(), hits.stream().map(h -> h.object().getId()).toList(), hits.size(), null);
        return hits.stream().map(h -> new SemanticSearchService.Hit(access.show(h.object()), h.similarity())).toList();
    }

    public Map<UUID, List<Neighbour>> linked(Collection<UUID> ids, String linkType, Direction direction, int limit) {
        Access access = policy.current();
        Set<UUID> starts = access.full() ? Set.copyOf(ids) : queries.visible(ids, access.rows());
        Map<UUID, List<Neighbour>> found = queries.linked(starts, linkType, direction, limit, access.rows());
        log.objects(access, "links", found.values().stream().flatMap(List::stream).map(Neighbour::object).toList(), linkType);
        return ids.stream().distinct().collect(Collectors.toMap(id -> id, id -> found.getOrDefault(id, List.of()).stream()
                .map(n -> new Neighbour(n.linkId(), n.properties(), access.show(n.object()))).toList()));
    }

    public List<Reached> traverse(UUID start, String linkType, Direction direction, int depth) {
        Access access = policy.current();
        requireVisible(access, start);
        List<Reached> reached = queries.traverse(start, linkType, direction, depth, access.rows());
        log.objects(access, "links", reached.stream().map(Reached::object).toList(), linkType);
        return reached.stream().map(r -> new Reached(access.show(r.object()), r.depth())).toList();
    }

    public Graph graph(UUID root, Collection<String> linkTypes, int depth) {
        Access access = policy.current();
        requireVisible(access, root);
        Graph graph = queries.graph(root, linkTypes, depth, access.rows());
        log.objects(access, "graph", graph.nodes().stream().map(Reached::object).toList(), null);
        return new Graph(graph.nodes().stream().map(n -> new Reached(access.show(n.object()), n.depth())).toList(), graph.edges(), graph.truncated());
    }

    public List<OntologyObject> path(UUID from, UUID to, int maxHops) {
        Access access = policy.current();
        requireVisible(access, from);
        requireVisible(access, to);
        List<OntologyObject> path = queries.path(from, to, maxHops, access.rows());
        log.objects(access, "path", path, null);
        return path.stream().map(access::show).toList();
    }

    /** Pairs that wait for a decision, with both objects. */
    public List<ResolutionService.Pair> duplicates(int limit) {
        Access access = policy.current();
        List<ResolutionService.Pair> all = duplicates.pending(limit);
        Set<UUID> visible = queries.visible(all.stream().flatMap(p -> Stream.of(p.a().getId(), p.b().getId())).toList(), access.rows());
        List<ResolutionService.Pair> pairs = all.stream().filter(p -> visible.contains(p.a().getId()) && visible.contains(p.b().getId())).toList();
        log.objects(access, "duplicates", pairs.stream().flatMap(p -> Stream.of(p.a(), p.b())).toList(), null);
        return pairs.stream().map(p -> new ResolutionService.Pair(p.id(), access.show(p.a()), access.show(p.b()), p.matchType(), p.confidence(), p.features(), p.createdAt())).toList();
    }

    // Values over time ---------------------------------------------------------------------------------

    public List<Observation> observations(UUID id, String metric, Range range) {
        Access access = policy.current();
        requireMetrics(access, requireVisible(access, id), Set.of(metric));
        List<Observation> values = observations.read(id, metric, range);
        values(access, List.of(id), Set.of(metric), values.size());
        return values;
    }

    public Map<UUID, List<Observation>> observations(Collection<UUID> ids, String metric, Range range) {
        Access access = policy.current();
        Set<UUID> visible = access.full() ? Set.copyOf(ids) : queries.visible(ids, access.rows());
        histories.typesOf(visible).values().stream().distinct().forEach(type -> requireMetrics(access, type, Set.of(metric)));
        Map<UUID, List<Observation>> values = observations.read(visible, metric, range);
        values(access, visible, Set.of(metric), values.values().stream().mapToInt(List::size).sum());
        return ids.stream().distinct().collect(Collectors.toMap(id -> id, id -> values.getOrDefault(id, List.of())));
    }

    public List<ObservationService.Overview> overview(UUID id) {
        Access access = policy.current();
        UUID type = requireVisible(access, id);
        List<ObservationService.Overview> overview = observations.overview(id).stream().filter(o -> access.sees(type, o.metric().sensitivity())).toList();
        values(access, List.of(id), overview.stream().map(o -> o.metric().apiName()).collect(Collectors.toSet()), overview.size());
        return overview;
    }

    public List<ObservationService.Compared> compare(List<UUID> ids, List<String> metricNames, Range range) {
        Access access = policy.current();
        if (!access.full()) ids.forEach(id -> requireMetrics(access, requireVisible(access, id), Set.copyOf(metricNames)));
        List<ObservationService.Compared> compared = observations.compare(ids, metricNames, range);
        values(access, ids, Set.copyOf(metricNames), compared.stream().mapToInt(c -> c.values().size()).sum());
        return compared;
    }

    public Screener.Result screen(Screener.Request request) {
        Access access = policy.current();
        TypeDefinition type = visibleType(access, request.objectType());
        access.requireVisible(type, request.filters());
        Screener.Result result = screener.screen(request, access.rows());
        Set<String> used = result.columns().stream().map(Screener.Column::metric).collect(Collectors.toCollection(TreeSet::new));
        requireMetrics(access, type.id(), used);
        log.search(access, "screen", type.id(), result.rows().stream().map(Screener.Row::id).toList(), result.totalCount(),
                String.join(", ", used) + (request.filters() == null || request.filters().isEmpty() ? "" : " where " + criteria(request.filters())));
        return new Screener.Result(result.columns(), result.rows().stream().map(r -> {
            JsonNode properties = access.show(type.id(), r.properties());
            return new Screener.Row(r.id(), ObjectLabel.of(properties, type.name()), properties, r.cells());
        }).toList(), result.totalCount(), result.currencies());
    }

    private void requireMetrics(Access access, UUID type, Set<String> names) {
        if (access.full()) return;
        for (String name : names) {
            if (!access.sees(type, metrics.get(name).metric().sensitivity())) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not show the metric " + name);
        }
    }

    private void values(Access access, Collection<UUID> ids, Set<String> metricNames, long results) {
        Set<Sensitivity> classes = metricNames.stream().map(m -> metrics.get(m).metric().sensitivity()).collect(Collectors.toSet());
        log.values(access, "values", histories.typesOf(ids), classes, results, String.join(", ", new TreeSet<>(metricNames)));
    }

    // Cohorts ------------------------------------------------------------------------------------------

    public CohortQuery.Outcome cohort(CohortDefinition definition, LocalDate asOf) {
        Access access = policy.current();
        List<UUID> types = requireCohort(access, definition);
        CohortQuery.Outcome outcome = cohorts.count(definition, asOf, access.rows());
        log.types(access, "cohort", types, outcome.patients(), String.join("; ", definition.describe()));
        return outcome;
    }

    /** The patients of a cohort, in the order of their ids. */
    public List<OntologyObject> cohortMembers(CohortDefinition definition, LocalDate asOf, int limit, int offset) {
        Access access = policy.current();
        List<UUID> types = requireCohort(access, definition);
        List<UUID> ids = cohorts.members(definition, asOf, access.rows(), Math.clamp(limit, 1, ObjectQueryService.MAX_PAGE), Math.max(0, offset));
        Map<UUID, OntologyObject> found = objects.byIds(ids);
        log.search(access, "cohort members", types.getFirst(), ids, ids.size(), String.join("; ", definition.describe()));
        return ids.stream().map(found::get).filter(Objects::nonNull).map(access::show).toList();
    }

    /** Whether somebody may ask for these criteria. Returns the types that they read, patients first. */
    private List<UUID> requireCohort(Access access, CohortDefinition definition) {
        List<TypeDefinition> types = cohorts.types(definition);
        types.forEach(access::requireType);
        types.stream().skip(1).forEach(t -> access.requireClass(t, Sensitivity.CLINICAL, "the clinical data of " + t.name()));
        CohortQuery.properties(definition).forEach(p -> access.requireVisible(types.getFirst(), p));
        requireMetrics(access, types.getFirst().id(), definition.criteria().stream().map(CohortDefinition.Criterion::metric).filter(Objects::nonNull).collect(Collectors.toSet()));
        return types.stream().map(TypeDefinition::id).toList();
    }

    // Records about objects ------------------------------------------------------------------------------

    /** Actions with the state of the object before and after. */
    public List<ActionRecord> actions(List<ActionRecord> all) {
        Access access = policy.current();
        Set<UUID> visible = queries.visible(all.stream().map(ActionRecord::objectId).filter(Objects::nonNull).distinct().toList(), access.rows());
        Map<UUID, UUID> targets = access.full() ? Map.of() : actions.types(null).stream().collect(Collectors.toMap(ActionType::id, ActionType::targetTypeId));
        List<ActionRecord> records = access.full() ? all : all.stream()
                .filter(r -> access.sees(targets.get(r.actionTypeId())) && (r.objectId() == null || visible.contains(r.objectId()))).map(r -> {
                    UUID type = targets.get(r.actionTypeId());
                    boolean everything = access.sees(type, Sensitivity.IDENTIFYING) && access.sees(type, Sensitivity.CLINICAL);
                    return new ActionRecord(r.id(), r.actionTypeId(), r.actionType(), r.objectId(), r.status(), r.performedBy(), r.performedAt(), access.show(type, r.params()),
                            access.show(type, r.beforeState()), access.show(type, r.afterState()), r.objectVersion(), r.sessionId(), everything ? r.reasoning() : null, r.decidedBy(), r.decidedAt(),
                            everything ? r.decisionComment() : null, r.errorMessage());
                }).toList();
        about(access, "actions", records.stream().map(ActionRecord::objectId).filter(Objects::nonNull).distinct().toList());
        return records;
    }

    /** Runs of workflows know the object that started them. What the steps made of it is for those who may see everything about it. */
    public List<WorkflowRun> runs(List<WorkflowRun> all) {
        Access access = policy.current();
        Map<UUID, UUID> types = histories.typesOf(all.stream().map(ObjectReader::startedBy).flatMap(Optional::stream).distinct().toList());
        List<WorkflowRun> runs = access.full() ? all : all.stream().map(r -> {
            UUID type = startedBy(r).map(types::get).orElse(null);
            if (type == null || access.seesEverything(type)) return r;
            ObjectNode trigger = ((ObjectNode) r.trigger()).objectNode();
            trigger.set("event", r.trigger().path("event"));
            return new WorkflowRun(r.id(), r.workflowId(), r.status(), trigger, r.results().stream().map(s -> new WorkflowRun.StepResult(s.step(), s.type(), s.status(), null, null, s.attempts(),
                    s.durationMs(), s.finishedAt())).toList(), r.error(), r.createdBy(), r.createdAt(), r.startedAt(), r.finishedAt(), r.resumeAt(), r.steps(), r.position(), r.attempt(), r.depth());
        }).toList();
        about(access, "workflow runs", types.keySet().stream().filter(id -> access.seesEverything(types.get(id))).toList());
        return runs;
    }

    private void about(Access access, String operation, List<UUID> ids) {
        histories.typesOf(ids).entrySet().stream().collect(Collectors.groupingBy(Map.Entry::getValue, Collectors.mapping(Map.Entry::getKey, Collectors.toList())))
                .forEach((type, some) -> log.about(access, operation, type, some, some.size(), null));
    }

    private static Optional<UUID> startedBy(WorkflowRun run) {
        try {
            return Optional.of(UUID.fromString(run.trigger().at("/object/id").asString("")));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Records as a source delivered them, or conversations of others. They can say anything about anybody, so they are for those without restrictions. */
    public <T> List<T> raw(String operation, List<T> records, Function<T, Object> id) {
        Access access = policy.current();
        if (!access.full()) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not show " + operation);
        if (!records.isEmpty()) {
            log.append(access.purpose(), operation, List.of(), List.of(), List.of(), records.size(), records.stream().limit(20).map(r -> String.valueOf(id.apply(r))).collect(Collectors.joining(", ")));
        }
        return records;
    }

    // Before changes -------------------------------------------------------------------------------------

    /**
     * Fails if the data profile does not allow the current user to write these properties.
     *
     * @param id null for a new object
     */
    public void requireWrite(String objectType, UUID id, JsonNode properties) {
        requireWrite(objectType, id, properties != null && properties.isObject() ? properties.propertyNames() : List.of());
    }

    public void requireWrite(String objectType, UUID id, Collection<String> properties) {
        Access access = policy.current();
        if (access.full()) return;
        if (id != null) requireVisible(access, id);
        TypeDefinition type = objectType != null ? schema.type(objectType) : schema.type(requireVisible(access, id));
        access.requireWrite(type, properties);
    }

    /** For many records at once. They can hit objects that the user does not see, so there must be no restriction of rows. */
    public void requireBulkWrite(Map<String, Set<String>> propertiesByType) {
        Access access = policy.current();
        if (access.full()) return;
        propertiesByType.forEach((name, properties) -> {
            TypeDefinition type = schema.type(name);
            access.requireWrite(type, properties);
            if (access.restrictsRowsOf(type)) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile shows only a part of the " + name + " objects, so they cannot be written in bulk");
        });
    }

    /** Values over time are written for objects by the ids of their sources, so whoever writes them must not have restrictions. */
    public void requireValueWrite() {
        if (!policy.current().full()) throw new OntologyException(ErrorCode.FORBIDDEN, "Your data profile does not allow to write values over time");
    }

    /** Which properties somebody searched with. The values can name people and are left out. */
    private static String criteria(List<Filter> filters) {
        return filters == null || filters.isEmpty() ? null : filters.stream().map(f -> f.property() + " " + f.operator()).collect(Collectors.joining(", "));
    }
}
