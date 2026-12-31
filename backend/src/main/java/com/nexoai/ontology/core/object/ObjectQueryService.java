package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Searches, aggregates and follows links. All work happens in SQL, and every result is limited.
 *
 * {@code rows} is a condition on {@code o} that starts with AND, or an empty text: which objects the reader may see. What the
 * reader may see of them is up to {@code ObjectReader}.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ObjectQueryService {

    public static final int MAX_PAGE = 200;
    public static final int MAX_DEPTH = 5;
    public static final int MAX_NODES = 1_000;
    private static final int MAX_GROUPS = 200;

    public enum Direction { OUTGOING, INCOMING, BOTH }

    public enum Aggregation { COUNT, SUM, AVG, MIN, MAX }

    /** {@code cursor} is null on the last page. */
    public record Page(List<OntologyObject> items, String cursor) {
        public boolean hasNextPage() {
            return cursor != null;
        }
    }

    public record Group(JsonNode group, BigDecimal value, long count) {}

    /** A node with its distance from the start. */
    public record Reached(OntologyObject object, int depth) {}

    public record Edge(UUID id, String linkType, UUID sourceId, UUID targetId, JsonNode properties) {}

    /** A link seen from one of its ends. */
    public record Neighbour(UUID linkId, JsonNode properties, OntologyObject object) {}

    /** {@code truncated} tells that the graph is larger than what may be returned. */
    public record Graph(List<Reached> nodes, List<Edge> edges, boolean truncated) {}

    private final SchemaCatalog schema;
    private final ObjectStore store;
    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public Page search(ObjectQuery query, String rows) {
        TypeDefinition type = schema.type(query.objectType());
        int limit = Math.clamp(query.limit(), 1, MAX_PAGE);
        List<Object> parameters = new ArrayList<>(List.of(type.id()));
        String where = PropertySql.where(type, query.filters(), parameters, vault);

        Property property = query.sort() == null ? null : type.requireProperty(query.sort().property());
        if (property != null) requireReadable(property);
        if (property != null && !property.dataType().isOrdered()) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, property.name() + " cannot be sorted");
        }
        boolean descending = property == null || query.sort().descending();
        String key = property == null ? "o.created_at" : PropertySql.value(property);
        if (query.cursor() != null) where += after(key, descending, property, query.cursor(), parameters);
        String direction = descending ? " DESC" : " ASC";
        parameters.add(limit + 1);
        List<Keyed> found = jdbc.query(ObjectStore.SELECT + ", (" + key + ")::text AS sort_key" + ObjectStore.FROM
                + "WHERE o.object_type_id = ? AND o.deleted_at IS NULL" + where + rows
                + " ORDER BY " + key + direction + " NULLS LAST, o.id" + direction + " LIMIT ?",
                (rs, i) -> new Keyed(store.row().mapRow(rs, i), rs.getString("sort_key")), parameters.toArray());

        boolean more = found.size() > limit;
        List<Keyed> page = more ? found.subList(0, limit) : found;
        return new Page(page.stream().map(Keyed::object).toList(), more ? cursor(page.getLast()) : null);
    }

    public long count(String objectType, List<Filter> filters, String rows) {
        TypeDefinition type = schema.type(objectType);
        List<Object> parameters = new ArrayList<>(List.of(type.id()));
        String where = PropertySql.where(type, filters == null ? List.of() : filters, parameters, vault);
        return jdbc.queryForObject("SELECT count(*) FROM ontology_objects o WHERE o.object_type_id = ? AND o.deleted_at IS NULL"
                + where + rows, Long.class, parameters.toArray());
    }

    private record Keyed(OntologyObject object, String key) {}

    private String cursor(Keyed last) {
        ObjectNode position = mapper.createObjectNode().put("k", last.key()).put("id", last.object().getId().toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(position.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Condition for rows behind the cursor, in an order where missing values come last. */
    private String after(String key, boolean descending, Property property, String cursor, List<Object> parameters) {
        String value;
        UUID id;
        try {
            JsonNode position = mapper.readTree(Base64.getUrlDecoder().decode(cursor));
            value = position.path("k").asString(null);
            id = UUID.fromString(position.path("id").asString(""));
        } catch (RuntimeException e) {
            throw new OntologyException(ErrorCode.INVALID_REQUEST, "Invalid cursor");
        }
        String beyond = descending ? "<" : ">";
        if (value == null) {
            parameters.add(id);
            return " AND " + key + " IS NULL AND o.id " + beyond + " ?";
        }
        String cast = property == null ? "?::timestamptz" : property.dataType().isNumeric() ? "?::numeric" : "?";
        parameters.addAll(List.of(value, value, id));
        return " AND (" + key + " " + beyond + " " + cast + " OR (" + key + " = " + cast + " AND o.id " + beyond + " ?) OR "
                + key + " IS NULL)";
    }

    /** One value over all matching objects, or one per value of {@code groupBy}, largest groups first. */
    public List<Group> aggregate(String objectType, Aggregation operation, String propertyName, String groupBy,
                                 List<Filter> filters, String rows) {
        TypeDefinition type = schema.type(objectType);
        String aggregate = "count(*)::numeric";
        if (operation != Aggregation.COUNT) {
            Property property = type.requireProperty(propertyName);
            requireReadable(property);
            if (!property.dataType().isNumeric()) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, operation + " needs a numeric property");
            }
            aggregate = operation.name() + "(" + PropertySql.value(property) + ")";
        }
        if (groupBy != null) requireReadable(type.requireProperty(groupBy));
        String group = groupBy == null ? "NULL::jsonb" : PropertySql.json(type.requireProperty(groupBy));
        List<Object> parameters = new ArrayList<>(List.of(type.id()));
        String where = PropertySql.where(type, filters == null ? List.of() : filters, parameters, vault);
        return jdbc.query("SELECT " + group + " AS grp, " + aggregate + " AS value, count(*) AS n FROM ontology_objects o"
                + " WHERE o.object_type_id = ? AND o.deleted_at IS NULL" + where + rows
                + (groupBy == null ? "" : " GROUP BY 1") + " ORDER BY n DESC, grp LIMIT " + MAX_GROUPS,
                (rs, i) -> new Group(rs.getString("grp") == null ? null : mapper.readTree(rs.getString("grp")),
                        rs.getBigDecimal("value"), rs.getLong("n")), parameters.toArray());
    }

    /** The database cannot sort, group or add up what it cannot read. */
    private static void requireReadable(Property property) {
        if (property.sensitivity() == Sensitivity.IDENTIFYING) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, property.name() + " is encrypted. It cannot be used for sorting, grouping or calculating");
        }
    }

    /** Directly linked objects for many start objects at once, at most {@code limit} for each. */
    public Map<UUID, List<Neighbour>> linked(Collection<UUID> ids, String linkTypeName, Direction direction, int limit, String rows) {
        LinkDefinition type = schema.link(linkTypeName);
        Map<UUID, List<Neighbour>> result = new HashMap<>();
        ids.forEach(id -> result.put(id, new ArrayList<>()));
        UUID[] start = ids.toArray(UUID[]::new);
        String outgoing = "SELECT l.source_id AS from_id, l.target_id AS to_id, l.created_at AS linked_at, l.id AS link_id, l.properties AS link_properties FROM object_links l WHERE l.source_id = ANY(?) AND l.link_type_id = ?";
        String incoming = "SELECT l.target_id AS from_id, l.source_id AS to_id, l.created_at AS linked_at, l.id AS link_id, l.properties AS link_properties FROM object_links l WHERE l.target_id = ANY(?) AND l.link_type_id = ?";
        List<Object> parameters = new ArrayList<>(List.of(start, type.id()));
        String links = switch (direction) {
            case OUTGOING -> outgoing;
            case INCOMING -> incoming;
            case BOTH -> {
                parameters.addAll(List.of(start, type.id()));
                yield outgoing + " UNION ALL " + incoming;
            }
        };
        parameters.add(Math.clamp(limit, 1, MAX_PAGE));
        jdbc.query(ObjectStore.SELECT + ", n.from_id, n.link_id, n.link_properties FROM (SELECT x.*, row_number() OVER (PARTITION BY x.from_id"
                + " ORDER BY x.linked_at, x.to_id) AS position FROM (" + links + ") x JOIN ontology_objects o ON o.id = x.to_id WHERE o.deleted_at IS NULL" + rows + ") n"
                + " JOIN ontology_objects o ON o.id = n.to_id AND n.position <= ? JOIN object_types t ON t.id = o.object_type_id"
                + " ORDER BY n.from_id, n.position", rs -> {
            result.get(rs.getObject("from_id", UUID.class)).add(new Neighbour(rs.getObject("link_id", UUID.class),
                    mapper.readTree(rs.getString("link_properties")), store.row().mapRow(rs, 0)));
        }, parameters.toArray());
        return result;
    }

    /** Those of the objects that the condition lets through. */
    public Set<UUID> visible(Collection<UUID> ids, String rows) {
        if (rows.isEmpty() || ids.isEmpty()) return new HashSet<>(ids);
        return new HashSet<>(jdbc.queryForList("SELECT o.id FROM ontology_objects o WHERE o.id = ANY(?)" + rows, UUID.class, (Object) ids.toArray(UUID[]::new)));
    }

    /** An object and everything that is linked to it directly, by id, also if it was deleted. */
    public List<UUID> neighbourhood(UUID id) {
        return jdbc.queryForList("SELECT ?::uuid UNION (SELECT target_id FROM object_links WHERE source_id = ? UNION SELECT source_id FROM object_links WHERE target_id = ? LIMIT 5000)",
                UUID.class, id, id, id);
    }

    /** Objects reachable over links of one type, nearest first, without the start. */
    public List<Reached> traverse(UUID start, String linkTypeName, Direction direction, int depth, String rows) {
        LinkDefinition type = schema.link(linkTypeName);
        List<Reached> reached = reach(store.get(start).getId(), new UUID[]{type.id()}, direction, depth, rows);
        return reached.isEmpty() ? reached : reached.subList(1, reached.size());
    }

    public Graph graph(UUID root, Collection<String> linkTypes, int depth, String rows) {
        UUID[] types = linkTypes == null || linkTypes.isEmpty() ? null
                : linkTypes.stream().map(name -> schema.link(name).id()).toArray(UUID[]::new);
        List<Reached> nodes = reach(store.get(root).getId(), types, Direction.BOTH, depth, rows);
        UUID[] ids = nodes.stream().map(n -> n.object().getId()).toArray(UUID[]::new);
        List<Object> parameters = new ArrayList<>(List.of(ids, ids));
        if (types != null) parameters.add(types);
        List<Edge> edges = jdbc.query("""
                SELECT l.id, t.api_name, l.source_id, l.target_id, l.properties FROM object_links l JOIN link_types t ON t.id = l.link_type_id
                 WHERE l.source_id = ANY(?) AND l.target_id = ANY(?)
                """ + (types == null ? "" : " AND l.link_type_id = ANY(?)") + " LIMIT " + MAX_NODES * 5,
                (rs, i) -> new Edge(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), mapper.readTree(rs.getString(5))), parameters.toArray());
        return new Graph(nodes, edges, nodes.size() >= MAX_NODES);
    }

    private List<Reached> reach(UUID start, UUID[] linkTypes, Direction direction, int depth, String rows) {
        String filter = linkTypes == null ? "" : " AND l.link_type_id = ANY(?)";
        List<Object> parameters = new ArrayList<>(List.of(start));
        List<String> steps = new ArrayList<>();
        if (direction != Direction.INCOMING) {
            steps.add("SELECT l.target_id FROM object_links l WHERE l.source_id = w.id" + filter);
            if (linkTypes != null) parameters.add(linkTypes);
        }
        if (direction != Direction.OUTGOING) {
            steps.add("SELECT l.source_id FROM object_links l WHERE l.target_id = w.id" + filter);
            if (linkTypes != null) parameters.add(linkTypes);
        }
        parameters.add(Math.clamp(depth, 0, MAX_DEPTH));
        // The recursion works level by level and stops when the outer LIMIT is satisfied
        return jdbc.query("WITH RECURSIVE walk(id, depth) AS (SELECT ?::uuid, 0 UNION"
                + " SELECT n.id, w.depth + 1 FROM walk w CROSS JOIN LATERAL (" + String.join(" UNION ALL ", steps) + ") n(id)"
                + " WHERE w.depth < ?),"
                + " nearest AS (SELECT id, min(depth) AS depth FROM (SELECT * FROM walk LIMIT " + MAX_NODES * 10 + ") w"
                + " GROUP BY id ORDER BY 2, 1 LIMIT " + MAX_NODES + ")"
                + ObjectStore.SELECT + ", n.depth FROM nearest n JOIN ontology_objects o ON o.id = n.id"
                + " JOIN object_types t ON t.id = o.object_type_id WHERE o.deleted_at IS NULL" + rows + " ORDER BY n.depth, o.id",
                (rs, i) -> new Reached(store.row().mapRow(rs, i), rs.getInt("depth")), parameters.toArray());
    }

    /** A shortest path over links of any type and direction, or an empty list, also if it leads over an object that must not be shown. */
    public List<OntologyObject> path(UUID from, UUID to, int maxHops, String rows) {
        UUID start = store.get(from).getId(), end = store.get(to).getId();
        Map<UUID, UUID> cameFrom = new HashMap<>();
        cameFrom.put(start, null);
        List<UUID> frontier = List.of(start);
        for (int hop = 0; hop < Math.clamp(maxHops, 1, 6) && !cameFrom.containsKey(end) && !frontier.isEmpty(); hop++) {
            UUID[] ids = frontier.toArray(UUID[]::new);
            List<UUID> next = new ArrayList<>();
            jdbc.query("""
                    SELECT source_id, target_id FROM object_links WHERE source_id = ANY(?)
                    UNION ALL
                    SELECT target_id, source_id FROM object_links WHERE target_id = ANY(?)
                    """, rs -> {
                UUID neighbour = rs.getObject(2, UUID.class);
                if (!cameFrom.containsKey(neighbour)) {
                    cameFrom.put(neighbour, rs.getObject(1, UUID.class));
                    next.add(neighbour);
                }
            }, ids, ids);
            frontier = cameFrom.size() > 50_000 ? List.of() : next;
        }
        if (!cameFrom.containsKey(end)) return List.of();
        List<UUID> path = new ArrayList<>();
        for (UUID step = end; step != null; step = cameFrom.get(step)) path.addFirst(step);
        if (visible(path, rows).size() < path.size()) return List.of();
        Map<UUID, OntologyObject> objects = store.byIds(path);
        return path.stream().map(objects::get).toList();
    }
}
