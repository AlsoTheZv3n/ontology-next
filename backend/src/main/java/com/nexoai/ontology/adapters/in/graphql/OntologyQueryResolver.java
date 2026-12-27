package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.action.ActionEngine;
import com.nexoai.ontology.core.action.ActionRecord;
import com.nexoai.ontology.core.action.ActionType;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.object.ObjectLabel;
import com.nexoai.ontology.core.object.ObjectQuery;
import com.nexoai.ontology.core.object.ObjectQueryService;
import com.nexoai.ontology.core.object.ObjectQueryService.Aggregation;
import com.nexoai.ontology.core.object.ObjectQueryService.Direction;
import com.nexoai.ontology.core.object.ObjectQueryService.Edge;
import com.nexoai.ontology.core.object.ObjectQueryService.Group;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.schema.Lifecycle;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import graphql.schema.DataFetchingEnvironment;
import org.dataloader.DataLoader;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.graphql.execution.BatchLoaderRegistry;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/** Reads objects, their links and the schema. */
@Controller
public class OntologyQueryResolver {

    private static final String LINKED = "linkedObjects";

    /** Everything that decides which objects a {@code linkedObjects} field returns. */
    record LinkedKey(UUID objectId, String linkType, Direction direction, int limit) {
        LinkedKey withoutObject() {
            return new LinkedKey(null, linkType, direction, limit);
        }
    }

    /** {@code totalCount} is resolved separately, so that it is only counted when a client asks for it. */
    record PageView(List<ObjectView> items, boolean hasNextPage, String cursor, ObjectQuery query) {}

    record Node(UUID id, String objectType, String label, Object properties, int depth) {}

    record GraphView(List<Node> nodes, List<EdgeView> edges, boolean truncated) {}

    record EdgeView(UUID id, UUID sourceId, UUID targetId, String linkType, String label, Object properties) {}

    /** A link of an object and what is at its other end. */
    record LinkedView(UUID id, String linkType, Object properties, ObjectView object) {}

    record AggregateView(Object group, Object value, long count) {}

    private final ObjectQueryService queries;
    private final ObjectStore objects;
    private final SchemaCatalog schema;
    private final ActionEngine actions;
    private final InputMapper input;

    OntologyQueryResolver(ObjectQueryService queries, ObjectStore objects, SchemaCatalog schema, ActionEngine actions,
                          InputMapper input, BatchLoaderRegistry loaders) {
        this.queries = queries;
        this.objects = objects;
        this.schema = schema;
        this.actions = actions;
        this.input = input;
        loaders.<LinkedKey, List<LinkedView>>forName(LINKED)
                .registerMappedBatchLoader((keys, environment) -> Mono.fromSupplier(() -> linked(keys)));
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public PageView searchObjects(@Argument String objectType, @Argument List<Map<String, Object>> filter,
                                  @Argument Map<String, Object> sort, @Argument Map<String, Object> pagination) {
        ObjectQuery query = input.query(objectType, filter, sort, pagination);
        ObjectQueryService.Page page = queries.search(query);
        return new PageView(page.items().stream().map(ObjectView::of).toList(), page.hasNextPage(), page.cursor(), query);
    }

    @SchemaMapping(typeName = "ObjectPage", field = "totalCount")
    @PreAuthorize("hasAuthority('objects:read')")
    public long totalCount(PageView page) {
        return queries.count(page.query().objectType(), page.query().filters());
    }

    @SchemaMapping(typeName = "OntologyObject", field = "transitions")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<Lifecycle.Transition> transitions(ObjectView source) {
        Lifecycle lifecycle = schema.type(source.objectType()).lifecycle();
        return lifecycle == null ? List.of() : lifecycle.from(source.properties().path(lifecycle.property()).asString(null));
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectView getObject(@Argument UUID id) {
        return ObjectView.of(objects.get(id));
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<AggregateView> aggregateObjects(@Argument String objectType, @Argument Aggregation operation,
                                                @Argument String property, @Argument String groupBy,
                                                @Argument List<Map<String, Object>> filter) {
        List<Group> groups = queries.aggregate(objectType, operation, property, groupBy, input.filters(filter));
        return groups.stream().map(g -> new AggregateView(g.group(), g.value(), g.count())).toList();
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<ObjectView> traverseLinks(@Argument UUID objectId, @Argument String linkType,
                                          @Argument Direction direction, @Argument Integer depth) {
        return queries.traverse(objectId, linkType, direction, depth).stream().map(r -> ObjectView.of(r.object())).toList();
    }

    @SchemaMapping(typeName = "OntologyObject", field = LINKED)
    @PreAuthorize("hasAuthority('objects:read')")
    public CompletableFuture<List<ObjectView>> linkedObjects(ObjectView source, @Argument String linkType,
                                                             @Argument Direction direction, @Argument Integer limit,
                                                             DataFetchingEnvironment environment) {
        return links(source, linkType, direction, limit, environment).thenApply(found -> found.stream().map(LinkedView::object).toList());
    }

    /** Like {@code linkedObjects}, with what the links themselves say. */
    @SchemaMapping(typeName = "OntologyObject", field = "links")
    @PreAuthorize("hasAuthority('objects:read')")
    public CompletableFuture<List<LinkedView>> links(ObjectView source, @Argument String linkType, @Argument Direction direction,
                                                     @Argument Integer limit, DataFetchingEnvironment environment) {
        DataLoader<LinkedKey, List<LinkedView>> loader = environment.getDataLoader(LINKED);
        return loader.load(new LinkedKey(source.id(), linkType, direction, limit));
    }

    /** One query per distinct combination of arguments, however many objects are on the page. */
    private Map<LinkedKey, List<LinkedView>> linked(Set<LinkedKey> keys) {
        Map<LinkedKey, List<LinkedView>> result = new HashMap<>();
        keys.stream().collect(Collectors.groupingBy(LinkedKey::withoutObject)).forEach((arguments, group) -> {
            Map<UUID, List<ObjectQueryService.Neighbour>> found = queries.linked(group.stream().map(LinkedKey::objectId).toList(),
                    arguments.linkType(), arguments.direction(), arguments.limit());
            group.forEach(key -> result.put(key, found.get(key.objectId()).stream()
                    .map(n -> new LinkedView(n.linkId(), key.linkType(), n.properties(), ObjectView.of(n.object()))).toList()));
        });
        return result;
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public GraphView loadObjectGraph(@Argument UUID rootObjectId, @Argument Integer depth,
                                     @Argument List<String> linkTypeFilter) {
        ObjectQueryService.Graph graph = queries.graph(rootObjectId, linkTypeFilter, depth);
        return new GraphView(graph.nodes().stream().map(n -> node(n.object(), n.depth())).toList(),
                graph.edges().stream().map(OntologyQueryResolver::edge).toList(), graph.truncated());
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<Node> findPath(@Argument UUID fromObjectId, @Argument UUID toObjectId, @Argument Integer maxHops) {
        List<OntologyObject> path = queries.path(fromObjectId, toObjectId, maxHops);
        return java.util.stream.IntStream.range(0, path.size()).mapToObj(i -> node(path.get(i), i)).toList();
    }

    private static Node node(OntologyObject object, int depth) {
        return new Node(object.getId(), object.getObjectTypeName(), ObjectLabel.of(object), object.getProperties(), depth);
    }

    private static EdgeView edge(Edge edge) {
        return new EdgeView(edge.id(), edge.sourceId(), edge.targetId(), edge.linkType(), edge.linkType(), edge.properties());
    }

    // Schema

    record LinkView(String apiName, String displayName, String description, String sourceObjectType, String targetObjectType, String cardinality,
                    List<PropertyView> properties) {
        static LinkView of(LinkDefinition link) {
            return new LinkView(link.name(), link.displayName(), link.description(), link.sourceType(), link.targetType(), link.cardinality().name(),
                    link.properties().stream().map(PropertyView::of).toList());
        }
    }

    record PropertyView(String apiName, String displayName, String dataType, boolean isPrimaryKey, boolean isRequired, List<String> enumValues,
                        String description, String unit, String sensitivity) {
        static PropertyView of(TypeDefinition.Property p) {
            return new PropertyView(p.name(), p.displayName(), p.dataType().name(), p.primaryKey(), p.required(), p.enumValues(), p.description(), p.unit(),
                    p.sensitivity().name());
        }
    }

    /** {@code linkTypes} start at the type, {@code incomingLinkTypes} end at it. */
    record TypeView(UUID id, String apiName, String displayName, String description, int schemaVersion,
                    List<PropertyView> properties, List<List<String>> keys, List<LinkView> linkTypes, List<LinkView> incomingLinkTypes) {}

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public TypeView getObjectType(@Argument String apiName) {
        return typeView(schema.type(apiName), schema.links());
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<TypeView> getAllObjectTypes() {
        List<LinkDefinition> links = schema.links();
        return schema.types().stream().map(type -> typeView(type, links)).toList();
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<LinkView> getLinkTypes(@Argument String sourceObjectType) {
        return schema.links().stream().filter(l -> sourceObjectType == null || l.sourceType().equals(sourceObjectType))
                .map(LinkView::of).toList();
    }

    private static TypeView typeView(TypeDefinition type, List<LinkDefinition> links) {
        return new TypeView(type.id(), type.name(), type.displayName(), type.description(), type.schemaVersion(),
                type.properties().stream().map(PropertyView::of).toList(),
                type.matchRules() == null ? List.of() : type.matchRules().keys().stream().map(MatchRules.Key::properties).toList(),
                links.stream().filter(l -> l.sourceTypeId().equals(type.id())).map(LinkView::of).toList(),
                links.stream().filter(l -> l.targetTypeId().equals(type.id())).map(LinkView::of).toList());
    }

    // Actions

    record ActionTypeView(UUID id, String apiName, String displayName, String targetObjectType, String operation,
                          boolean requiresApproval, Object validationRules) {
        static ActionTypeView of(ActionType type) {
            return new ActionTypeView(type.id(), type.name(), type.displayName(), type.targetType(),
                    type.operation().name(), type.requiresApproval(), type.validationRules());
        }
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('actions:read')")
    public List<ActionTypeView> getActionTypes(@Argument String objectType) {
        return actions.types(objectType).stream().map(ActionTypeView::of).toList();
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('actions:read')")
    public List<ActionRecord> getActionLog(@Argument UUID objectId, @Argument Integer limit) {
        return actions.log(objectId, limit);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('actions:read')")
    public List<ActionRecord> getPendingActions(@Argument Integer limit) {
        return actions.pending(null, limit);
    }
}
