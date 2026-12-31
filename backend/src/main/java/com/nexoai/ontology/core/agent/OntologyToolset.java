package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.config.websocket.WebSocketPublisher;
import com.nexoai.ontology.core.access.Access;
import com.nexoai.ontology.core.access.AccessPolicy;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.action.ActionEngine;
import com.nexoai.ontology.core.action.ActionRecord;
import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.object.ObjectQuery;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQueryService;
import com.nexoai.ontology.core.object.ObjectQueryService.Aggregation;
import com.nexoai.ontology.core.object.ObjectQueryService.Direction;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.nexoai.ontology.core.agent.ToolArguments.choice;
import static com.nexoai.ontology.core.agent.ToolArguments.filters;
import static com.nexoai.ontology.core.agent.ToolArguments.id;
import static com.nexoai.ontology.core.agent.ToolArguments.optionalText;
import static com.nexoai.ontology.core.agent.ToolArguments.text;

/** Reading objects and proposing actions. Nothing here changes an object: that needs a person. */
@Component
@RequiredArgsConstructor
class OntologyToolset implements AgentToolset {

    private static final int MAX_OBJECTS = 50;

    private final SchemaCatalog schema;
    private final MetricCatalog metrics;
    private final ObjectReader reader;
    private final AccessPolicy policy;
    private final ActionEngine actions;
    private final WebSocketPublisher events;

    @Override
    public List<AgentTool> tools() {
        return List.of(
                AgentTool.of("getSchema", "Lists all object types with their properties, link types and metrics. Metrics are values over time. Call it first.",
                        Permission.SCHEMA_READ, ToolSchema.object(), (a, s) -> describeSchema()),
                AgentTool.of("filterObjects", "Finds objects by property values. Use it for exact criteria.",
                        Permission.OBJECTS_READ, ToolSchema.object()
                                .required("objectType", "string", "Name of the object type").filters()
                                .optional("sortBy", "string", "Property to sort by")
                                .optional("descending", "boolean", "Largest first")
                                .optional("limit", "integer", "At most " + MAX_OBJECTS + ", default 20"),
                        (a, s) -> filterObjects(a)),
                AgentTool.of("searchObjects", "Finds objects whose text is close in meaning to a description.",
                        Permission.OBJECTS_READ, ToolSchema.object()
                                .required("objectType", "string", "Name of the object type")
                                .required("query", "string", "Description in natural language")
                                .optional("limit", "integer", "At most " + MAX_OBJECTS + ", default 10"),
                        (a, s) -> searchObjects(a)),
                AgentTool.of("getObject", "Returns one object with all its properties.", Permission.OBJECTS_READ,
                        ToolSchema.object().required("objectId", "string", "Id of the object"),
                        (a, s) -> view(reader.get(id(a, "objectId")))),
                AgentTool.of("aggregate", "Counts objects or computes sum, average, minimum or maximum of a property"
                                + " over all of them, optionally per value of another property.", Permission.OBJECTS_READ,
                        ToolSchema.object().required("objectType", "string", "Name of the object type")
                                .choice("operation", Aggregation.values(), "What to compute")
                                .optional("property", "string", "Numeric property; not needed for COUNT")
                                .optional("groupBy", "string", "Property to group by").filters(),
                        (a, s) -> reader.aggregate(text(a, "objectType"),
                                choice(Aggregation.class, a, "operation", Aggregation.COUNT),
                                optionalText(a, "property"), optionalText(a, "groupBy"), filters(a))),
                AgentTool.of("traverseLinks", "Follows links of one type from an object.", Permission.OBJECTS_READ,
                        ToolSchema.object().required("objectId", "string", "Id of the object to start from")
                                .required("linkType", "string", "Name of the link type")
                                .choice("direction", Direction.values(),
                                        "OUTGOING from source to target (default), INCOMING, or BOTH")
                                .optional("depth", "integer", "Number of steps, 1 to 5, default 1"),
                        (a, s) -> traverse(a)),
                AgentTool.of("listActions", "Lists the actions that can be proposed and the object type they apply to.",
                        Permission.ACTIONS_READ, ToolSchema.object().optional("objectType", "string", "Only for this type"),
                        (a, s) -> listActions(a)),
                AgentTool.of("proposeAction", "Proposes an action. It is not executed: a person sees the change and decides.",
                        Permission.ACTIONS_EXECUTE, ToolSchema.object()
                                .required("actionType", "string", "Name of the action")
                                .optional("objectId", "string", "Id of the object; omitted for actions that create one")
                                .required("params", "object", "Properties to set")
                                .required("reasoning", "string", "Why this is the right thing to do"),
                        this::proposeAction));
    }

    private Object describeSchema() {
        List<LinkDefinition> links = schema.links();
        List<MetricCatalog.Entry> known = metrics.all();
        Access access = policy.current();
        return schema.types().stream().filter(type -> access.sees(type.id())).map(type -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("objectType", type.name());
            if (type.description() != null) view.put("description", type.description());
            view.put("properties", type.properties().stream().filter(p -> access.sees(type.id(), p.sensitivity())).map(p -> {
                Map<String, Object> property = new LinkedHashMap<>();
                property.put("name", p.name());
                property.put("type", p.dataType());
                if (!p.enumValues().isEmpty()) property.put("values", p.enumValues());
                if (p.unit() != null) property.put("unit", p.unit());
                if (p.description() != null) property.put("description", p.description());
                return property;
            }).toList());
            view.put("links", links.stream().filter(l -> l.sourceTypeId().equals(type.id()))
                    .map(l -> l.name() + " -> " + l.targetType()).toList());
            List<Map<String, Object>> measured = known.stream().filter(m -> m.objectTypeId() == null || m.objectTypeId().equals(type.id())).filter(m -> access.sees(type.id(), m.metric().sensitivity())).map(m -> {
                Map<String, Object> metric = new LinkedHashMap<>();
                metric.put("name", m.name());
                if (m.metric().unit() != null) metric.put("unit", m.metric().unit());
                if (m.metric().description() != null) metric.put("description", m.metric().description());
                return metric;
            }).toList();
            if (!measured.isEmpty()) view.put("metrics", measured);
            return view;
        }).toList();
    }

    private Object filterObjects(JsonNode a) {
        String type = text(a, "objectType"), sortBy = optionalText(a, "sortBy");
        List<Filter> filters = filters(a);
        ObjectQueryService.Page page = reader.search(new ObjectQuery(type, filters,
                sortBy == null ? null : new ObjectQuery.Sort(sortBy, a.path("descending").asBoolean(false)), limit(a, 20), null));
        return Map.of("objects", page.items().stream().map(OntologyToolset::view).toList(),
                "totalCount", page.hasNextPage() ? reader.count(type, filters) : page.items().size());
    }

    private Object searchObjects(JsonNode a) {
        return reader.similar(text(a, "query"), text(a, "objectType"), limit(a, 10), 0).stream()
                .map(hit -> Map.of("similarity", Math.round(hit.similarity() * 100) / 100.0, "object", view(hit.object())))
                .toList();
    }

    private Object traverse(JsonNode a) {
        return reader.traverse(id(a, "objectId"), text(a, "linkType"),
                        choice(Direction.class, a, "direction", Direction.OUTGOING), a.path("depth").asInt(1)).stream()
                .limit(MAX_OBJECTS).map(r -> Map.of("steps", r.depth(), "object", view(r.object()))).toList();
    }

    private Object listActions(JsonNode a) {
        return actions.types(optionalText(a, "objectType")).stream().map(t -> Map.of("actionType", t.name(),
                "description", t.description() == null ? t.displayName() : t.description(), "objectType", t.targetType(),
                "operation", t.operation(), "needsSecondPerson", t.requiresApproval())).toList();
    }

    private Object proposeAction(JsonNode a, UUID sessionId) {
        UUID objectId = optionalText(a, "objectId") == null ? null : id(a, "objectId");
        reader.requireWrite(actions.targetOf(text(a, "actionType")), objectId, a.path("params"));
        ActionRecord proposal = actions.propose(text(a, "actionType"), objectId, a.path("params"), sessionId,
                optionalText(a, "reasoning"));
        events.publish(TenantContext.getTenantId(), ObjectChangeEvent.of("PENDING_APPROVAL", proposal.objectId(), null));
        return Map.of("status", "The proposal waits for a decision by a person. It has not been executed.",
                "proposalId", proposal.id());
    }

    private static Map<String, Object> view(OntologyObject object) {
        return Map.of("id", object.getId(), "objectType", object.getObjectTypeName(), "properties", object.getProperties());
    }

    private static int limit(JsonNode a, int fallback) {
        return Math.clamp(a.path("limit").asInt(fallback), 1, MAX_OBJECTS);
    }
}
