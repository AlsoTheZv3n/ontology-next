package com.nexoai.ontology.core.observation;

import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Values over time in the database. Values are never overwritten: a new one takes the place of the earlier one, which stays readable. */
@Repository
@RequiredArgsConstructor
@Transactional
public class ObservationStore {

    /** @param knownFrom null for now */
    public record Incoming(UUID objectId, UUID metricId, Instant start, Instant end, Frequency frequency, BigDecimal value, String unit, String currency,
                           String reference, Instant knownFrom) {
        Incoming forObject(UUID other) {
            return other.equals(objectId) ? this : new Incoming(other, metricId, start, end, frequency, value, unit, currency, reference, knownFrom);
        }
    }

    /** @param restated values that took the place of another one */
    public record Written(int created, int restated, int unchanged) {}

    public record Series(UUID objectId, UUID metricId) {}

    /**
     * @param from      periods that end at this moment or later; null for all, like the other conditions
     * @param latest    only the last ones
     * @param source    name of a data source; null for the best one of each period
     * @param knownAt   what was known at this moment
     * @param history   all values that a period ever had, from all sources
     */
    public record Range(Instant from, Instant to, Integer latest, Frequency frequency, String source, Instant knownAt, boolean history) {
        public static Range latest(int count, Frequency frequency) {
            return new Range(null, null, count, frequency, null, null, false);
        }

        public Range withFrequency(Frequency f) {
            return new Range(from, to, latest, f, source, knownAt, history);
        }
    }

    private record Period(UUID objectId, UUID metricId, Instant start, Instant end) {}

    /** A value as it is or will be stored. {@code id} is null for a new one. */
    private static final class Version {
        UUID id;
        /** The object it was stored for; a merge gave it to another one. */
        UUID origin;
        Incoming content;
        Instant knownFrom, supersededAt;
        boolean changed;

        boolean says(Incoming other) {
            return content.value().compareTo(other.value()) == 0 && Objects.equals(content.unit(), other.unit()) && Objects.equals(content.currency(), other.currency());
        }
    }

    public static final int MAX_POINTS = 10_000;

    private final JdbcTemplate jdbc;

    /** Stores the values of one source. A value that is known already changes nothing. */
    public Written write(List<Incoming> values, UUID dataSourceId) {
        if (values.isEmpty()) return new Written(0, 0, 0);
        // Two writers with a new value for the same period would otherwise both store it as the current one
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 1))", rs -> { }, TenantContext.getTenantId() + "/" + dataSourceId);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Map<Period, List<Version>> known = known(values, dataSourceId);
        int created = 0, restated = 0, unchanged = 0;
        for (Incoming value : values.stream().sorted(Comparator.comparing(v -> moment(v, now))).toList()) {
            List<Version> versions = known.computeIfAbsent(new Period(value.objectId(), value.metricId(), value.start(), value.end()), k -> new ArrayList<>());
            boolean first = versions.isEmpty();
            if (!insert(versions, value, moment(value, now))) unchanged++;
            else if (first) created++;
            else restated++;
        }
        List<Version> all = known.values().stream().flatMap(List::stream).filter(v -> v.changed).toList();
        close(all.stream().filter(v -> v.id != null).toList());
        add(all.stream().filter(v -> v.id == null).toList(), dataSourceId, now);
        return new Written(created, restated, unchanged);
    }

    private static Instant moment(Incoming value, Instant now) {
        return value.knownFrom() == null ? now : value.knownFrom();
    }

    /** Puts a value to its place in time. Sources can deliver what they published years ago after what they published today. */
    private static boolean insert(List<Version> versions, Incoming value, Instant knownFrom) {
        int place = 0;
        while (place < versions.size() && !versions.get(place).knownFrom.isAfter(knownFrom)) place++;
        if (place > 0 && versions.get(place - 1).says(value)) return false;
        Version next = place < versions.size() ? versions.get(place) : null;
        if (place > 0) {
            versions.get(place - 1).supersededAt = knownFrom;
            versions.get(place - 1).changed = true;
        }
        if (next != null && next.says(value)) {   // it was known earlier than we thought
            next.knownFrom = knownFrom;
            next.changed = true;
            return false;
        }
        Version added = new Version();
        added.origin = versions.isEmpty() ? value.objectId() : versions.getFirst().origin;
        added.content = value;
        added.knownFrom = knownFrom;
        added.supersededAt = next == null ? null : next.knownFrom;
        added.changed = true;
        versions.add(place, added);
        return true;
    }

    private Map<Period, List<Version>> known(List<Incoming> values, UUID dataSourceId) {
        List<Period> ends = values.stream().map(v -> new Period(v.objectId(), v.metricId(), null, v.end())).distinct().toList();
        Map<Period, Map<UUID, List<Version>>> found = new HashMap<>();
        jdbc.query("""
                SELECT o.* FROM unnest(?::uuid[], ?::uuid[], ?::timestamptz[]) k(object_id, metric_id, ends_at)
                  JOIN observations o ON o.object_id = k.object_id AND o.metric_id = k.metric_id AND o.ends_at = k.ends_at
                 WHERE o.data_source_id IS NOT DISTINCT FROM ?::uuid
                 ORDER BY o.known_from, o.superseded_at NULLS LAST
                """, rs -> {
            Version v = new Version();
            v.id = rs.getObject("id", UUID.class);
            v.origin = rs.getObject("origin_object_id", UUID.class);
            v.content = new Incoming(rs.getObject("object_id", UUID.class), rs.getObject("metric_id", UUID.class), instant(rs, "starts_at"), instant(rs, "ends_at"), null,
                    rs.getBigDecimal("value"), rs.getString("unit"), rs.getString("currency"), null, null);
            v.knownFrom = instant(rs, "known_from");
            v.supersededAt = instant(rs, "superseded_at");
            found.computeIfAbsent(new Period(v.content.objectId(), v.content.metricId(), v.content.start(), v.content.end()), k -> new LinkedHashMap<>())
                    .computeIfAbsent(v.origin, k -> new ArrayList<>()).add(v);
        }, array(ends, Period::objectId), array(ends, Period::metricId), times(ends, Period::end), dataSourceId);
        // Two objects of the same source that were merged can both have a value for a period. The one that remained continues.
        Map<Period, List<Version>> known = new HashMap<>();
        found.forEach((period, byOrigin) -> known.put(period, byOrigin.getOrDefault(period.objectId(), byOrigin.values().iterator().next())));
        return known;
    }

    private void close(List<Version> versions) {
        if (versions.isEmpty()) return;
        jdbc.update("""
                UPDATE observations o SET known_from = k.known_from, superseded_at = k.superseded_at
                  FROM unnest(?::uuid[], ?::uuid[], ?::timestamptz[], ?::uuid[], ?::timestamptz[], ?::timestamptz[])
                       k(object_id, metric_id, ends_at, id, known_from, superseded_at)
                 WHERE o.object_id = k.object_id AND o.metric_id = k.metric_id AND o.ends_at = k.ends_at AND o.id = k.id
                """, array(versions, v -> v.content.objectId()), array(versions, v -> v.content.metricId()), times(versions, v -> v.content.end()),
                array(versions, v -> v.id), times(versions, v -> v.knownFrom), times(versions, v -> v.supersededAt));
    }

    private void add(List<Version> versions, UUID dataSourceId, Instant now) {
        if (versions.isEmpty()) return;
        jdbc.update("""
                INSERT INTO observations (object_id, origin_object_id, metric_id, data_source_id, starts_at, ends_at, frequency, value, unit, currency, reference,
                                          known_from, superseded_at, fetched_at)
                SELECT k.object_id, k.origin_object_id, k.metric_id, ?::uuid, k.starts_at, k.ends_at, k.frequency, k.value, k.unit, k.currency, k.reference,
                       k.known_from, k.superseded_at, ?
                  FROM unnest(?::uuid[], ?::uuid[], ?::uuid[], ?::timestamptz[], ?::timestamptz[], ?::text[], ?::numeric[], ?::text[], ?::text[], ?::text[],
                              ?::timestamptz[], ?::timestamptz[])
                       k(object_id, origin_object_id, metric_id, starts_at, ends_at, frequency, value, unit, currency, reference, known_from, superseded_at)
                """, dataSourceId, now.atOffset(ZoneOffset.UTC), array(versions, v -> v.content.objectId()), array(versions, v -> v.origin), array(versions, v -> v.content.metricId()),
                times(versions, v -> v.content.start()), times(versions, v -> v.content.end()),
                texts(versions, v -> v.content.frequency() == null ? null : v.content.frequency().name()),
                versions.stream().map(v -> v.content.value()).toArray(BigDecimal[]::new), texts(versions, v -> v.content.unit()),
                texts(versions, v -> v.content.currency()), texts(versions, v -> v.content.reference()), times(versions, v -> v.knownFrom),
                times(versions, v -> v.supersededAt));
    }

    /**
     * Values of several series, each in the order of time. If more than one source has a value for a period, one that was entered
     * here counts, then the source with the lowest priority number. Of a longer series, the last {@link #MAX_POINTS} are returned.
     */
    @Transactional(readOnly = true)
    public Map<Series, List<Observation>> read(Collection<Series> series, Range range) {
        return read(series, range, "");
    }

    /** Only annual values and those at a moment. */
    @Transactional(readOnly = true)
    public Map<Series, List<Observation>> readMain(Collection<Series> series, Range range) {
        return read(series, range, " AND (o.frequency = 'YEARLY' OR o.starts_at IS NULL)");
    }

    private Map<Series, List<Observation>> read(Collection<Series> series, Range range, String condition) {
        Map<Series, List<Observation>> found = new LinkedHashMap<>();
        if (series.isEmpty()) return found;
        List<Series> wanted = series.stream().distinct().toList();
        wanted.forEach(s -> found.put(s, new ArrayList<>()));
        List<Object> parameters = new ArrayList<>(List.of(array(wanted, Series::objectId), array(wanted, Series::metricId)));
        StringBuilder where = new StringBuilder(condition);
        if (range.knownAt() != null) {
            where.append(" AND o.known_from <= ? AND (o.superseded_at IS NULL OR o.superseded_at > ?)");
            parameters.addAll(List.of(time(range.knownAt()), time(range.knownAt())));
        } else if (!range.history()) {
            where.append(" AND o.superseded_at IS NULL");
        }
        if (range.from() != null) {
            where.append(" AND o.ends_at >= ?");
            parameters.add(time(range.from()));
        }
        if (range.to() != null) {
            where.append(" AND o.ends_at <= ?");
            parameters.add(time(range.to()));
        }
        if (range.frequency() != null) {
            where.append(" AND o.frequency = ?");
            parameters.add(range.frequency().name());
        }
        if (range.source() != null) {
            where.append(" AND d.api_name = ?");
            parameters.add(range.source());
        }
        parameters.add(range.latest() == null ? MAX_POINTS : Math.clamp(range.latest(), 1, MAX_POINTS));
        jdbc.query("SELECT k.object_id AS series_object, k.metric_id AS series_metric, s.* FROM unnest(?::uuid[], ?::uuid[]) k(object_id, metric_id) CROSS JOIN LATERAL (SELECT "
                + (range.history() ? "" : "DISTINCT ON (o.ends_at, o.starts_at) ")
                + """
                o.starts_at, o.ends_at, o.value, o.unit, o.currency, o.frequency, o.reference, o.known_from, o.superseded_at, o.fetched_at, d.api_name AS source
                  FROM observations o LEFT JOIN data_source_definitions d ON d.id = o.data_source_id
                 WHERE o.object_id = k.object_id AND o.metric_id = k.metric_id
                """ + where + " ORDER BY o.ends_at DESC, o.starts_at DESC, " + (range.history() ? "o.known_from DESC, " : "")
                + "(o.data_source_id IS NOT NULL), d.priority, o.known_from DESC, o.id LIMIT ?) s", rs -> {
            found.get(new Series(rs.getObject("series_object", UUID.class), rs.getObject("series_metric", UUID.class))).add(observation(rs));
        }, parameters.toArray());
        found.values().forEach(Collections::reverse);
        return found;
    }

    private static Observation observation(ResultSet rs) throws SQLException {
        String frequency = rs.getString("frequency");
        return new Observation(instant(rs, "starts_at"), instant(rs, "ends_at"), rs.getBigDecimal("value"), rs.getString("unit"), rs.getString("currency"),
                frequency == null ? null : Frequency.valueOf(frequency), rs.getString("source"), rs.getString("reference"), instant(rs, "known_from"),
                instant(rs, "superseded_at"), instant(rs, "fetched_at"));
    }

    /** Number of current values by metric. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> counts(UUID objectId) {
        Map<UUID, Long> counts = new HashMap<>();
        jdbc.query("SELECT metric_id, count(DISTINCT (ends_at, starts_at)) FROM observations WHERE object_id = ? AND superseded_at IS NULL GROUP BY metric_id", rs -> {
            counts.put(rs.getObject(1, UUID.class), rs.getLong(2));
        }, objectId);
        return counts;
    }

    /** Removes values that a source delivered, at most {@code limit}. Returns how many. */
    public int deleteFromSource(UUID dataSourceId, int limit) {
        return jdbc.update("DELETE FROM observations WHERE (tableoid, ctid) IN (SELECT tableoid, ctid FROM observations WHERE data_source_id = ? LIMIT ?)",
                dataSourceId, limit);
    }

    /** The values of an object that is merged into another one belong to that one from now on. */
    public int move(UUID loser, UUID winner) {
        return jdbc.update("UPDATE observations SET object_id = ? WHERE object_id = ?", winner, loser);
    }

    /**
     * Undoes {@link #move}. Has to be called after the objects are separate again. Periods that a source of the loser delivered in
     * the meantime go along, unless the winner has a record of the same source.
     */
    public void moveBack(UUID loser, UUID winner) {
        jdbc.update("""
                WITH RECURSIVE merged(id) AS (
                    SELECT ?::uuid UNION SELECT o.id FROM ontology_objects o JOIN merged m ON o.merged_into = m.id)
                UPDATE observations SET object_id = ? WHERE object_id = ? AND origin_object_id IN (SELECT id FROM merged)
                """, loser, loser, winner);
        jdbc.update("""
                UPDATE observations SET object_id = ?, origin_object_id = ?
                 WHERE object_id = ? AND data_source_id IN (SELECT data_source_id FROM object_sources WHERE object_id = ?)
                   AND data_source_id NOT IN (SELECT data_source_id FROM object_sources WHERE object_id = ? AND data_source_id IS NOT NULL)
                """, loser, loser, winner, loser, winner);
    }

    private static <T> UUID[] array(List<T> items, Function<T, UUID> id) {
        return items.stream().map(id).toArray(UUID[]::new);
    }

    private static <T> String[] texts(List<T> items, Function<T, String> text) {
        return items.stream().map(text).toArray(String[]::new);
    }

    private static <T> String[] times(List<T> items, Function<T, Instant> time) {
        return items.stream().map(time).map(t -> t == null ? null : t.toString()).toArray(String[]::new);
    }

    private static OffsetDateTime time(Instant t) {
        return t.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
