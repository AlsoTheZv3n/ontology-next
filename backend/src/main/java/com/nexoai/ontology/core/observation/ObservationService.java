package com.nexoai.ontology.core.observation;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.medical.MedicalData;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.LinkService.ExternalRef;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.observation.ObservationStore.Incoming;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import com.nexoai.ontology.core.observation.ObservationStore.Series;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.Violation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Takes and returns values over time: of metrics, for objects. */
@Service
@RequiredArgsConstructor
public class ObservationService {

    /**
     * A value as another system sends it. The object is named by its id here, or by its type and the id it has at the source.
     *
     * @param objectSource name of the data source that delivers the object; null for the one that sends the value
     * @param start        null for a value at a moment
     * @param end          last day of the period, or the moment
     * @param publishedAt  null if unknown; then the value counts as known from now on
     */
    public record Item(UUID objectId, String objectType, String externalId, String objectSource, String metric, String start, String end, BigDecimal value,
                       String unit, String currency, String reference, String publishedAt) {}

    public record Rejected(int index, String metric, List<Violation> reasons) {}

    /** Sums over all portions of a request. {@code rejections} has the first ones only. */
    public static final class Totals {
        private static final int MAX_REPORTED = 1_000;
        public int created, restated, unchanged, rejected;
        public final List<Rejected> rejections = new ArrayList<>();

        void reject(Rejected r) {
            rejected++;
            if (rejections.size() < MAX_REPORTED) rejections.add(r);
        }
    }

    private static final int MAX_DIGITS = 100;
    private static final int MAX_SERIES = 200;

    private final ObservationStore store;
    private final MetricCatalog metrics;
    private final SchemaCatalog schema;
    private final ObjectStore objects;
    private final LinkService links;
    private final DataSourceStore sources;
    private final AuditEventService audit;
    private final Screener screener;
    private final MedicalData medical;
    private final Clock clock;

    /** Stores a portion of values. Those that do not fit are reported, the others are written. */
    @Transactional
    public void write(DataSource source, UUID run, List<Item> items, int offset, Totals totals) {
        Map<String, MetricCatalog.Entry> known = metrics.all().stream().collect(Collectors.toMap(MetricCatalog.Entry::name, m -> m));
        UUID sourceId = source == null ? null : source.id();
        Targets targets = targets(items, sourceId);
        List<Incoming> values = new ArrayList<>();
        int rejectedBefore = totals.rejected;
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            List<Violation> problems = new ArrayList<>();
            MetricCatalog.Entry metric = known.get(item.metric());
            if (metric == null) problems.add(new Violation("metric", item.metric() == null ? "is required" : "There is no metric " + item.metric()));
            Target target = targets.of(item, problems);
            Instant start = moment("start", item.start(), problems), end = moment("end", item.end(), problems), published = moment("publishedAt", item.publishedAt(), problems);
            if (item.end() == null || item.end().isBlank()) problems.add(new Violation("end", "is required"));
            else if (start != null && end != null && start.isAfter(end)) problems.add(new Violation("start", "is after the end"));
            if (item.value() == null) problems.add(new Violation("value", "is required"));
            else if (item.value().precision() > MAX_DIGITS || Math.abs(item.value().scale()) > MAX_DIGITS) problems.add(new Violation("value", "has too many digits"));
            if (item.reference() != null && item.reference().length() > 1000) problems.add(new Violation("reference", "can have up to 1000 characters"));
            if (metric != null) check(metric, item, target, problems);
            if (!problems.isEmpty()) {
                totals.reject(new Rejected(offset + i, item.metric(), problems));
                continue;
            }
            Frequency frequency = start == null ? metric.metric().frequency() : Frequency.of(start, end);
            values.add(new Incoming(target.id(), metric.id(), start, end, frequency, item.value(), metric.metric().unit() == null ? item.unit() : metric.metric().unit(),
                    item.currency(), item.reference(), published));
        }
        Set<UUID> clinical = known.values().stream().filter(m -> m.metric().sensitivity() == Sensitivity.CLINICAL).map(MetricCatalog.Entry::id).collect(Collectors.toSet());
        if (values.stream().anyMatch(v -> clinical.contains(v.metricId()))) medical.check(sourceId);
        // The objects were looked up a moment ago; since then, one can have become part of another
        Map<UUID, UUID> now = objects.hold(values.stream().map(Incoming::objectId).collect(Collectors.toSet()));
        ObservationStore.Written written = store.write(values.stream().map(v -> v.forObject(now.getOrDefault(v.objectId(), v.objectId()))).toList(), sourceId);
        totals.created += written.created();
        totals.restated += written.restated();
        totals.unchanged += written.unchanged();
        if (run != null) sources.addValuesToRun(run, items.size(), written, totals.rejected - rejectedBefore);
        else if (source != null && source.type() == ConnectorType.PUSH) sources.delivered(sourceId);   // others record their loads
        if (source == null && written.created() + written.restated() > 0) {
            audit.record("DATA", "OBSERVATIONS_WRITTEN", "object", values.size() == 1 ? values.getFirst().objectId() : null,
                    Map.of("created", written.created(), "restated", written.restated(), "metrics", items.stream().map(Item::metric).filter(known::containsKey).distinct().sorted().toList()));
        }
    }

    private static void check(MetricCatalog.Entry metric, Item item, Target target, List<Violation> problems) {
        Metric m = metric.metric();
        if (target != null && metric.objectTypeId() != null && !metric.objectTypeId().equals(target.typeId())) {
            problems.add(new Violation("metric", m.apiName() + " belongs to objects of the type " + m.objectType()));
        }
        if (item.unit() != null && m.unit() != null && !item.unit().equals(m.unit())) problems.add(new Violation("unit", m.apiName() + " is measured in " + m.unit()));
        if (item.unit() != null && item.unit().length() > 50) problems.add(new Violation("unit", "can have up to 50 characters"));
        if (m.monetary() && !isCurrency(item.currency())) problems.add(new Violation("currency", "has to be a currency code such as USD"));
        if (!m.monetary() && item.currency() != null) problems.add(new Violation("currency", m.apiName() + " is no amount of money"));
    }

    private static boolean isCurrency(String code) {
        try {
            return code != null && Currency.getInstance(code) != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Instant moment(String field, String text, List<Violation> problems) {
        try {
            return Moments.parse(text);
        } catch (IllegalArgumentException e) {
            problems.add(new Violation(field, e.getMessage()));
            return null;
        }
    }

    // Objects ----------------------------------------------------------------------------------------

    private record Target(UUID id, UUID typeId) {}

    private record Name(String objectType, ExternalRef ref) {}

    private interface Targets {
        /** Null, with an entry in {@code problems}, if there is no such object. */
        Target of(Item item, List<Violation> problems);
    }

    /** Finds the objects of all items with a few queries. */
    private Targets targets(List<Item> items, UUID ownSource) {
        Map<UUID, Target> byId = new HashMap<>();
        Set<UUID> ids = items.stream().map(Item::objectId).filter(Objects::nonNull).collect(Collectors.toSet());
        objects.byIds(ids).forEach((id, o) -> byId.put(id, target(o)));
        ids.stream().filter(id -> !byId.containsKey(id)).forEach(id -> objects.find(id).ifPresent(o -> byId.put(id, target(o))));   // merged ones

        Map<String, UUID> sourceIds = new HashMap<>();
        items.stream().map(Item::objectSource).filter(Objects::nonNull).distinct().forEach(name -> sources.byName(name).ifPresent(s -> sourceIds.put(name, s.id())));
        Map<Name, Target> byName = new HashMap<>();
        Map<String, Set<ExternalRef>> wanted = new LinkedHashMap<>();
        for (Item item : items) {
            if (item.objectId() != null || item.objectType() == null || item.externalId() == null) continue;
            if (item.objectSource() != null && !sourceIds.containsKey(item.objectSource())) continue;
            wanted.computeIfAbsent(item.objectType(), t -> new HashSet<>()).add(ref(item, sourceIds, ownSource));
        }
        wanted.forEach((typeName, refs) -> schema.findType(typeName).ifPresent(type -> links.find(type.id(), refs)
                .forEach((ref, id) -> byName.put(new Name(typeName, ref), new Target(id, type.id())))));

        return (item, problems) -> {
            Target found;
            if (item.objectId() != null) found = byId.get(item.objectId());
            else if (item.objectType() == null || item.externalId() == null) {
                problems.add(new Violation("externalId", "Name the object by objectId, or by objectType and externalId"));
                return null;
            } else if (item.objectSource() != null && !sourceIds.containsKey(item.objectSource())) {
                problems.add(new Violation("objectSource", "There is no data source " + item.objectSource()));
                return null;
            } else found = byName.get(new Name(item.objectType(), ref(item, sourceIds, ownSource)));
            if (found == null) problems.add(new Violation(item.objectId() != null ? "objectId" : "externalId", "There is no such object"));
            return found;
        };
    }

    private static ExternalRef ref(Item item, Map<String, UUID> sourceIds, UUID ownSource) {
        return new ExternalRef(item.objectSource() == null ? ownSource : sourceIds.get(item.objectSource()), item.externalId());
    }

    private static Target target(OntologyObject o) {
        return new Target(o.getId(), o.getObjectTypeId());
    }

    // Reading ----------------------------------------------------------------------------------------

    /** @param objectId may be the id of an object that was merged into another one */
    @Transactional(readOnly = true)
    public List<Observation> read(UUID objectId, String metric, Range range) {
        Series series = new Series(objects.get(objectId).getId(), metrics.get(metric).id());
        return store.read(List.of(series), range).get(series);
    }

    /** The same metric of many objects at once. */
    @Transactional(readOnly = true)
    public Map<UUID, List<Observation>> read(Collection<UUID> objectIds, String metric, Range range) {
        UUID id = metrics.get(metric).id();
        Map<UUID, List<Observation>> result = new LinkedHashMap<>();
        store.read(objectIds.stream().map(o -> new Series(o, id)).toList(), range).forEach((series, values) -> result.put(series.objectId(), values));
        return result;
    }

    /**
     * What is known about an object: each metric with its last value and the number of values.
     *
     * @param stale the last value is older than it should be
     */
    public record Overview(Metric metric, long count, Observation latest, boolean stale) {}

    @Transactional(readOnly = true)
    public List<Overview> overview(UUID objectId) {
        UUID id = objects.get(objectId).getId();
        Map<UUID, Long> counts = store.counts(id);
        List<MetricCatalog.Entry> present = metrics.all().stream().filter(m -> counts.containsKey(m.id())).toList();
        List<Series> series = present.stream().map(m -> new Series(id, m.id())).toList();
        Map<Series, List<Observation>> latest = new HashMap<>(store.readMain(series, Range.latest(1, null)));   // the year rather than its last quarter
        latest.putAll(store.read(series.stream().filter(s -> latest.get(s).isEmpty()).toList(), Range.latest(1, null)));
        Instant now = clock.instant();
        Set<String> overdue = screener.overdueSources(now);
        return present.stream().map(m -> {
            Observation last = latest.get(new Series(id, m.id())).getFirst();
            return new Overview(m.metric(), counts.get(m.id()), last, Freshness.isStale(last, overdue, now));
        }).toList();
    }

    /** One line of a comparison. */
    public record Compared(UUID objectId, String metric, List<Observation> values) {}

    /**
     * Several metrics of several objects. Without a frequency, metrics that have none of their own are given with their annual values
     * and those at a moment, so that quarters and years are not mixed.
     */
    @Transactional(readOnly = true)
    public List<Compared> compare(List<UUID> objectIds, List<String> metricNames, Range range) {
        if (objectIds.isEmpty() || metricNames.isEmpty() || objectIds.size() * metricNames.size() > MAX_SERIES) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Name objects and metrics, " + MAX_SERIES + " series at most");
        }
        List<UUID> ids = objectIds.stream().map(id -> objects.get(id).getId()).distinct().toList();
        List<Compared> compared = new ArrayList<>();
        for (String name : metricNames.stream().distinct().toList()) {
            MetricCatalog.Entry metric = metrics.get(name);
            Range chosen = range.withFrequency(range.frequency() == null ? metric.metric().frequency() : range.frequency());
            List<Series> series = ids.stream().map(id -> new Series(id, metric.id())).toList();
            Map<Series, List<Observation>> found = chosen.frequency() != null ? store.read(series, chosen) : store.readMain(series, chosen);
            series.forEach(s -> compared.add(new Compared(s.objectId(), name, found.get(s))));
        }
        return compared;
    }

    public static OntologyException invalid(IllegalArgumentException e) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, e.getMessage());
    }
}
