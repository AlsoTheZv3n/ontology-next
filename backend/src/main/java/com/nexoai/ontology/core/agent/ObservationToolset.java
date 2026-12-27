package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.SourceInfo;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.lineage.LineageService;
import com.nexoai.ontology.core.object.ObjectLabel;
import com.nexoai.ontology.core.object.ObjectQuery.Operator;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.observation.Frequency;
import com.nexoai.ontology.core.observation.Freshness;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.Moments;
import com.nexoai.ontology.core.observation.Observation;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import com.nexoai.ontology.core.observation.Screener;
import com.nexoai.ontology.core.observation.Screener.Column;
import com.nexoai.ontology.core.observation.Screener.Measure;
import com.nexoai.ontology.core.security.Permission;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.nexoai.ontology.core.agent.ToolArguments.choice;
import static com.nexoai.ontology.core.agent.ToolArguments.filters;
import static com.nexoai.ontology.core.agent.ToolArguments.id;
import static com.nexoai.ontology.core.agent.ToolArguments.invalid;
import static com.nexoai.ontology.core.agent.ToolArguments.optionalText;
import static com.nexoai.ontology.core.agent.ToolArguments.text;

/** Values over time, and where values come from. Every result names its sources. */
@Component
@RequiredArgsConstructor
class ObservationToolset implements AgentToolset {

    private static final int MAX_POINTS = 100, MAX_ROWS = 50, MAX_OBJECTS = 10, MAX_METRICS = 10, MAX_CHANGES = 20;
    private static final String FREQUENCY = "Without it, annual values and those at a moment are used";

    private final ObservationService observations;
    private final MetricCatalog metrics;
    private final Screener screener;
    private final ObjectStore objects;
    private final LineageService lineage;
    private final DataSourceStore sources;
    private final Clock clock;

    @Override
    public List<AgentTool> tools() {
        return List.of(
                AgentTool.of("queryObservations", "Returns the values of a metric of one object over time, such as the revenue of the last five years.",
                        Permission.OBJECTS_READ, ToolSchema.object().required("objectId", "string", "Id of the object")
                                .required("metric", "string", "Name of the metric")
                                .optional("from", "string", "Periods that end on this day or later, such as 2020-01-01")
                                .optional("to", "string", "Periods that end on this day or earlier")
                                .optional("latest", "integer", "Only the last ones, at most " + MAX_POINTS + ", default 20")
                                .choice("frequency", Frequency.values(), FREQUENCY)
                                .optional("knownAt", "string", "What was known on this day, before later corrections"),
                        (a, s) -> query(a)),
                AgentTool.of("screen", "Finds objects by the last value of metrics, or by its change against the year before, optionally with conditions on"
                                + " properties. Example: companies with a revenue above a billion that grew by more than 10 percent.",
                        Permission.OBJECTS_READ, ToolSchema.object().required("objectType", "string", "Name of the object type")
                                .property("conditions", Map.of("type", "array", "description", "All of them have to match", "items", Map.of("type", "object",
                                        "required", List.of("metric", "operator", "value"), "properties", Map.of("metric", Map.of("type", "string"),
                                                "measure", Map.of("type", "string", "enum", names(Measure.values()), "description", "VALUE (default), or CHANGE in percent"),
                                                "operator", Map.of("type", "string", "enum", List.of("GREATER_THAN", "GREATER_OR_EQUAL", "LESS_THAN", "LESS_OR_EQUAL", "EQUALS")),
                                                "value", Map.of("type", "number"), "frequency", Map.of("type", "string", "enum", names(Frequency.values()))))))
                                .property("show", Map.of("type", "array", "items", Map.of("type", "string"), "description", "More metrics to show"))
                                .filters().optional("sortBy", "string", "Metric to sort by; default the first condition")
                                .choice("sortMeasure", Measure.values(), "VALUE or CHANGE")
                                .optional("descending", "boolean", "Largest first, default true")
                                .optional("limit", "integer", "At most " + MAX_ROWS + ", default 20"),
                        (a, s) -> screen(a)),
                AgentTool.of("compare", "Returns several metrics of several objects next to each other.", Permission.OBJECTS_READ,
                        ToolSchema.object().property("objectIds", Map.of("type", "array", "items", Map.of("type", "string"), "description", "2 to " + MAX_OBJECTS + " objects"))
                                .property("metrics", Map.of("type", "array", "items", Map.of("type", "string"), "description", "1 to " + MAX_METRICS + " metrics"))
                                .optional("from", "string", "Periods that end on this day or later").optional("to", "string", "Periods that end on this day or earlier")
                                .optional("latest", "integer", "Number of values per object and metric, default 1")
                                .choice("frequency", Frequency.values(), FREQUENCY),
                        (a, s) -> compare(a)),
                AgentTool.of("getSources", "Tells where a value comes from: for a property who delivered or changed it and when, for a metric which source"
                                + " published which value when, with the attribution and terms of the source.", Permission.OBJECTS_READ,
                        ToolSchema.object().required("objectId", "string", "Id of the object").optional("property", "string", "Name of a property")
                                .optional("metric", "string", "Name of a metric; give either a property or a metric")
                                .optional("end", "string", "Last day of the period, for a metric; default the last one"),
                        (a, s) -> sources(a)));
    }

    private Object query(JsonNode a) {
        OntologyObject object = objects.get(id(a, "objectId"));
        String metric = text(a, "metric");
        int latest = Math.clamp(a.path("latest").asInt(20), 1, MAX_POINTS);
        Range range = new Range(day(a, "from"), day(a, "to"), latest, frequency(a, "frequency"), null, day(a, "knownAt"), false);
        List<Observation> values = observations.compare(List.of(object.getId()), List.of(metric), range).getFirst().values();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("object", ObjectLabel.of(object));
        result.put("metric", metric);
        result.put("values", values.stream().map(v -> view(v, false)).toList());
        if (values.size() == latest) result.put("note", "There can be earlier values");
        if (!values.isEmpty() && range.to() == null && Freshness.isStale(values.getLast(), overdue(), clock.instant())) result.put("stale", "The last value is older than it should be");
        return withSources(result, values);
    }

    private Object screen(JsonNode a) {
        List<Screener.Condition> conditions = a.path("conditions").valueStream().map(c -> new Screener.Condition(
                new Column(text(c, "metric"), choice(Measure.class, c, "measure", Measure.VALUE), frequency(c, "frequency")),
                choice(Operator.class, c, "operator", null), c.path("value").isNumber() ? c.path("value").decimalValue() : number(text(c, "value")))).toList();
        String sortBy = optionalText(a, "sortBy");
        Column sort = sortBy == null ? null : new Column(sortBy, choice(Measure.class, a, "sortMeasure", Measure.VALUE), null);
        List<Column> show = a.path("show").valueStream().map(m -> new Column(m.asString(), Measure.VALUE, null)).toList();
        Set<Column> columns = new LinkedHashSet<>(conditions.stream().map(Screener.Condition::column).toList());
        columns.addAll(show);
        Screener.Result found = screener.screen(new Screener.Request(text(a, "objectType"), filters(a), conditions, List.copyOf(columns), sort,
                a.path("descending").asBoolean(true), Math.clamp(a.path("limit").asInt(20), 1, MAX_ROWS), 0));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalCount", found.totalCount());
        result.put("objects", found.rows().stream().map(row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.id());
            view.put("name", row.label());
            for (int i = 0; i < found.columns().size(); i++) {
                Column column = found.columns().get(i);
                Screener.Cell cell = row.cells().get(i);
                String name = column.metric() + (column.measure() == Measure.CHANGE ? " change in %" : "") + (column.frequency() == null ? "" : " " + column.frequency());
                view.put(name, cell.value() == null ? "no value" : cell(cell));
            }
            return view;
        }).toList());
        if (found.currencies().size() > 1) result.put("note", "The amounts are in different currencies and were not converted: " + String.join(", ", found.currencies()));
        return withSources(result, found.rows().stream().flatMap(r -> r.cells().stream()).map(Screener.Cell::source));
    }

    private static Map<String, Object> cell(Screener.Cell c) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("value", c.value());
        if (c.base() != null) view.put("previous", c.base() + " at " + Moments.format(c.baseEnd()));
        if (c.currency() != null) view.put("currency", c.currency());
        view.put("end", Moments.format(c.end()));
        if (c.source() != null) view.put("source", c.source());
        if (c.stale()) view.put("stale", true);
        return view;
    }

    private Object compare(JsonNode a) {
        List<UUID> ids = a.path("objectIds").valueStream().map(v -> uuid(v.asString(""))).toList();
        List<String> names = a.path("metrics").valueStream().map(v -> v.asString("")).toList();
        if (ids.isEmpty() || ids.size() > MAX_OBJECTS || names.isEmpty() || names.size() > MAX_METRICS) {
            throw invalid("Give up to " + MAX_OBJECTS + " objectIds and up to " + MAX_METRICS + " metrics");
        }
        int latest = Math.clamp(a.path("latest").asInt(1), 1, MAX_POINTS / (ids.size() * names.size()) + 1);
        List<ObservationService.Compared> compared = observations.compare(ids, names, new Range(day(a, "from"), day(a, "to"), latest, frequency(a, "frequency"), null, null, false));
        Map<UUID, String> labels = compared.stream().map(ObservationService.Compared::objectId).distinct().collect(Collectors.toMap(i -> i, i -> ObjectLabel.of(objects.get(i))));
        List<Observation> all = compared.stream().flatMap(c -> c.values().stream()).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("series", compared.stream().map(c -> Map.of("object", labels.get(c.objectId()), "objectId", c.objectId(), "metric", c.metric(),
                "values", c.values().stream().map(v -> view(v, false)).toList())).toList());
        Set<String> currencies = all.stream().map(Observation::currency).filter(Objects::nonNull).collect(Collectors.toSet());
        if (currencies.size() > 1) result.put("note", "The amounts are in different currencies: " + currencies);
        return withSources(result, all);
    }

    private Object sources(JsonNode a) {
        OntologyObject object = objects.get(id(a, "objectId"));
        String property = optionalText(a, "property"), metric = optionalText(a, "metric");
        if ((property == null) == (metric == null)) throw invalid("Give either property or metric");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("object", ObjectLabel.of(object));
        if (property != null) {
            List<LineageService.Entry> changes = lineage.of(object.getId(), property).stream().limit(MAX_CHANGES).toList();
            result.put("value", object.getProperties().path(property));
            result.put("changes", changes.stream().map(c -> {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("value", c.newValue());
                view.put("by", c.sourceName() == null ? c.sourceType() : c.sourceName());
                view.put("at", c.changedAt());
                return view;
            }).toList());
            return withSources(result, changes.stream().map(LineageService.Entry::sourceName));
        }
        Instant end = day(a, "end");
        if (end == null) {
            List<Observation> last = observations.compare(List.of(object.getId()), List.of(metric), Range.latest(1, null)).getFirst().values();
            if (!last.isEmpty()) end = last.getFirst().end();
        }
        List<Observation> values = observations.read(object.getId(), metric, new Range(end, end, MAX_CHANGES, null, null, null, true));
        result.put("metric", metric);
        result.put("unit", metrics.get(metric).metric().unit());
        result.put("published", values.stream().map(v -> view(v, true)).toList());
        return withSources(result, values);
    }

    // ------------------------------------------------------------------------------------------------

    private static Map<String, Object> view(Observation v, boolean detailed) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (v.start() != null) view.put("start", Moments.format(v.start()));
        view.put("end", Moments.format(v.end()));
        view.put("value", v.value());
        if (v.currency() != null) view.put("currency", v.currency());
        if (v.unit() != null) view.put("unit", v.unit());
        view.put("source", v.source() == null ? "entered here" : v.source());
        if (v.reference() != null) view.put("reference", v.reference());
        if (detailed) {
            view.put("publishedAt", Moments.format(v.knownFrom()));
            if (v.supersededAt() != null) view.put("replacedAt", Moments.format(v.supersededAt()));
            view.put("fetchedAt", v.fetchedAt());
        }
        return view;
    }

    private Object withSources(Map<String, Object> result, List<Observation> values) {
        return withSources(result, values.stream().map(Observation::source));
    }

    private Object withSources(Map<String, Object> result, java.util.stream.Stream<String> names) {
        Set<String> used = names.filter(Objects::nonNull).collect(Collectors.toSet());
        List<Map<String, Object>> infos = new ArrayList<>();
        for (SourceInfo source : all()) {
            if (!used.contains(source.name())) continue;
            Map<String, Object> view = new LinkedHashMap<>(Map.of("source", source.name(), "name", source.displayName()));
            if (source.attribution() != null) view.put("attribution", source.attribution());
            if (source.termsUrl() != null) view.put("terms", source.termsUrl());
            if (source.overdue()) view.put("stale", "Nothing new arrived since " + source.lastDeliveryAt());
            infos.add(view);
        }
        if (!infos.isEmpty()) result.put("sources", infos);
        return result;
    }

    private List<SourceInfo> all() {
        Instant now = clock.instant();
        return sources.all().stream().map(s -> SourceInfo.of(s, now)).toList();
    }

    private Set<String> overdue() {
        return all().stream().filter(SourceInfo::overdue).map(SourceInfo::name).collect(Collectors.toSet());
    }

    private static Instant day(JsonNode a, String name) {
        try {
            return Moments.parse(optionalText(a, name));
        } catch (IllegalArgumentException e) {
            throw invalid("The argument " + name + ": " + e.getMessage());
        }
    }

    private static Frequency frequency(JsonNode a, String name) {
        return optionalText(a, name) == null ? null : choice(Frequency.class, a, name, null);
    }

    private static java.math.BigDecimal number(String text) {
        try {
            return new java.math.BigDecimal(text);
        } catch (NumberFormatException e) {
            throw invalid("The value " + text + " is not a number");
        }
    }

    private static UUID uuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw invalid("'" + text + "' is not an id");
        }
    }

    private static List<String> names(Object[] values) {
        return Arrays.stream(values).map(Object::toString).toList();
    }
}
