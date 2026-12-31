package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.TenantKeys;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Records who read data about people: objects of types with identifying or clinical properties, and values of clinical
 * metrics. See docs/access-log.md.
 *
 * An entry is written before the data is handed over. If that fails, the data is not handed over either.
 */
@Service
@RequiredArgsConstructor
public class AccessLog {

    /** @param objects null if the access was not about single objects but about all of a type, as in an export */
    public record Entry(long seq, Instant at, String actor, AccessChannel channel, UUID sessionId, String operation, List<String> objectTypes, List<UUID> objectIds,
                        List<String> classes, long resultCount, String detail, String purpose, String ipAddress, String requestId) {}

    /** Every condition can be null. @param before only entries before this number, for the next page */
    public record Filter(Collection<UUID> objects, String objectType, String actor, AccessChannel channel, Instant from, Instant to, Long before) {}

    /** @param problem null if every entry is as it was written; otherwise what is wrong with {@code seq} */
    public record Verification(boolean intact, long entries, Long seq, String problem, Long lastSeq, String lastHash) {}

    private record Stored(Entry entry, int keyVersion, String previous, String hash) {}

    private static final String START = "0".repeat(64);
    private static final int PAGE = 1000;

    private final JdbcTemplate jdbc;
    private final TenantKeys keys;
    private final AuditEventService audit;
    private final ObjectMapper mapper;

    /** Somebody gets to see these objects. */
    @Transactional
    public void objects(Access access, String operation, Collection<OntologyObject> objects, String detail) {
        if (objects.isEmpty()) return;
        write(access, operation, objects.stream().map(OntologyObject::getObjectTypeId).collect(Collectors.toSet()),
                objects.stream().map(OntologyObject::getId).distinct().toList(), null, objects.size(), detail);
    }

    /** Somebody searched, and gets to see these objects of one type. An empty result is an answer as well. */
    @Transactional
    public void search(Access access, String operation, UUID typeId, Collection<UUID> objects, long results, String detail) {
        write(access, operation, Set.of(typeId), List.copyOf(objects), null, results, detail);
    }

    /** Somebody gets to see something about single objects, such as their history. */
    @Transactional
    public void about(Access access, String operation, UUID typeId, Collection<UUID> objects, long results, String detail) {
        write(access, operation, Set.of(typeId), List.copyOf(objects), null, results, detail);
    }

    /** Somebody gets to see something about all objects of these types, such as a sum or an export. */
    @Transactional
    public void types(Access access, String operation, Collection<UUID> typeIds, long results, String detail) {
        write(access, operation, typeIds, null, null, results, detail);
    }

    /** Somebody gets to see values over time. */
    @Transactional
    public void values(Access access, String operation, Map<UUID, UUID> objectsWithType, Set<Sensitivity> metrics, long results, String detail) {
        Set<Sensitivity> classes = EnumSet.noneOf(Sensitivity.class);
        classes.addAll(metrics);
        classes.remove(Sensitivity.NONE);
        write(access, operation, Set.copyOf(objectsWithType.values()), List.copyOf(objectsWithType.keySet()), classes, results, detail);
    }

    /** @param classes null for those of the properties of the types */
    private void write(Access access, String operation, Collection<UUID> typeIds, List<UUID> objects, Set<Sensitivity> classes, long results, String detail) {
        if (typeIds.isEmpty()) return;
        Set<String> names = new TreeSet<>(), seen = new TreeSet<>();
        boolean[] sensitive = {false};
        jdbc.query("""
                SELECT t.api_name, p.sensitivity FROM object_types t
                  LEFT JOIN (SELECT DISTINCT object_type_id, sensitivity FROM property_types WHERE sensitivity <> 'NONE') p ON p.object_type_id = t.id WHERE t.id = ANY(?)
                """, rs -> {
            names.add(rs.getString(1));
            if (rs.getString(2) == null) return;
            sensitive[0] = true;
            seen.add(rs.getString(2));
        }, (Object) typeIds.toArray(UUID[]::new));
        if (classes != null) {
            seen.clear();
            classes.forEach(c -> seen.add(c.name()));
        }
        if (!sensitive[0] && seen.isEmpty()) return;
        append(access.purpose(), operation, List.copyOf(names), objects, List.copyOf(seen), results, detail);
    }

    /**
     * For what has no object type, such as rejected records or an emergency access.
     *
     * @param purpose what the data is needed for, if somebody said so
     */
    @Transactional
    public void append(String purpose, String operation, List<String> types, List<UUID> objects, List<String> classes, long results, String detail) {
        AccessChannel.Current via = AccessChannel.current();
        TenantKeys.LogKey key = keys.logKey();
        // One after the other, because each entry contains the hash of the one before it
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 2))", rs -> { }, TenantContext.getTenantId().toString());
        record Last(long seq, String hash) {}
        Last last = jdbc.query("SELECT seq, hash FROM access_log ORDER BY seq DESC LIMIT 1", (rs, i) -> new Last(rs.getLong(1), rs.getString(2))).stream().findFirst().orElse(new Last(0, START));
        Entry entry = new Entry(last.seq() + 1, Instant.now().truncatedTo(ChronoUnit.MICROS), TenantContext.getCurrentUser(), via.channel(), via.session(), operation, types, objects, classes,
                results, limit(detail, 2000), limit(purpose, 600), clientAddress(), limit(MDC.get("requestId"), 100));
        jdbc.update("""
                INSERT INTO access_log (seq, at, actor, channel, session_id, operation, object_types, object_ids, classes, result_count, detail, purpose, ip_address, request_id,
                                        key_version, previous, hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, entry.seq(), entry.at().atOffset(ZoneOffset.UTC), entry.actor(), entry.channel().name(), entry.sessionId(), operation, types.toArray(String[]::new),
                objects == null ? null : objects.toArray(UUID[]::new), classes.toArray(String[]::new), results, entry.detail(), entry.purpose(), entry.ipAddress(), entry.requestId(),
                key.version(), last.hash(), hash(entry, last.hash(), key));
    }

    /** Newest first. Looking into the log is recorded in the audit trail. */
    @Transactional
    public List<Entry> read(Filter f, int limit) {
        audit.record("PRIVACY", "ACCESS_LOG_READ", "access_log", f.objects() == null || f.objects().size() != 1 ? null : f.objects().iterator().next(), Map.of());
        StringBuilder where = new StringBuilder();
        List<Object> arguments = new ArrayList<>();
        condition(where, arguments, "actor = ?", f.actor());
        condition(where, arguments, "channel = ?", f.channel() == null ? null : f.channel().name());
        condition(where, arguments, "at >= ?", f.from() == null ? null : f.from().atOffset(ZoneOffset.UTC));
        condition(where, arguments, "at < ?", f.to() == null ? null : f.to().atOffset(ZoneOffset.UTC));
        condition(where, arguments, "seq < ?", f.before());
        int size = Math.clamp(limit, 1, 500);
        String newest = " ORDER BY seq DESC LIMIT " + size;
        if (f.objects() == null) {
            condition(where, arguments, "? = ANY(object_types)", f.objectType());
            return entries("SELECT * FROM access_log WHERE TRUE" + where + newest, arguments);
        }
        // Two questions with an index each: who saw these objects, and who saw everything of their type
        UUID[] ids = f.objects().toArray(UUID[]::new);
        List<Object> all = new ArrayList<>(List.of((Object) ids));
        all.addAll(arguments);
        all.add(ids);
        all.addAll(arguments);
        return entries("WITH single AS MATERIALIZED (SELECT * FROM access_log WHERE seq IN (SELECT system_access_log_about(?))" + where + "),"
                + " whole AS (SELECT * FROM access_log WHERE object_ids IS NULL AND object_types && ARRAY(SELECT DISTINCT t.api_name::text FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id"
                + " WHERE o.id = ANY(?))" + where + newest + ") SELECT * FROM (SELECT * FROM single UNION ALL SELECT * FROM whole) x" + newest, all);
    }

    private static void condition(StringBuilder where, List<Object> arguments, String condition, Object value) {
        if (value == null) return;
        where.append(" AND ").append(condition);
        arguments.add(value);
    }

    private List<Entry> entries(String sql, List<Object> arguments) {
        return jdbc.query(sql, (rs, i) -> stored(rs).entry(), arguments.toArray());
    }

    /** Recalculates every hash of the workspace. */
    @Transactional(readOnly = true)
    public Verification verify() {
        record Begin(long seq, String hash) {}
        Begin begin = jdbc.query("SELECT seq, hash FROM access_log_starts ORDER BY seq DESC LIMIT 1", (rs, i) -> new Begin(rs.getLong(1), rs.getString(2))).stream().findFirst().orElse(new Begin(0, START));
        long expected = begin.seq() + 1, count = 0;
        String previous = begin.hash();
        while (true) {
            List<Stored> page = jdbc.query("SELECT * FROM access_log WHERE seq >= ? ORDER BY seq LIMIT " + PAGE, (rs, i) -> stored(rs), expected);
            for (Stored s : page) {
                String problem = s.entry().seq() != expected ? "The entries " + expected + " to " + (s.entry().seq() - 1) + " are missing"
                        : !s.previous().equals(previous) ? "The entry does not continue the one before it"
                        : !s.hash().equals(hash(s.entry(), s.previous(), keys.logKey(s.keyVersion()))) ? "The entry was changed" : null;
                if (problem != null) return new Verification(false, count, s.entry().seq(), problem, null, null);
                previous = s.hash();
                expected++;
                count++;
            }
            if (page.size() < PAGE) return new Verification(true, count, null, null, expected == 1 ? null : expected - 1, expected == 1 ? null : previous);
        }
    }

    /** Removes entries from before this moment. */
    @Transactional
    public long trim(Instant before) {
        Long removed = jdbc.queryForObject("SELECT system_trim_access_log(?)", Long.class, before.atOffset(ZoneOffset.UTC));
        return removed == null ? 0 : removed;
    }

    private String hash(Entry entry, String previous, TenantKeys.LogKey key) {
        return key.sign(previous + "\n" + mapper.writeValueAsString(List.of(entry, TenantContext.getTenantId())));
    }

    private static Stored stored(ResultSet rs) throws SQLException {
        Entry entry = new Entry(rs.getLong("seq"), rs.getObject("at", OffsetDateTime.class).toInstant(), rs.getString("actor"), AccessChannel.valueOf(rs.getString("channel")),
                rs.getObject("session_id", UUID.class), rs.getString("operation"), list(rs.getArray("object_types"), String[].class), list(rs.getArray("object_ids"), UUID[].class),
                list(rs.getArray("classes"), String[].class), rs.getLong("result_count"), rs.getString("detail"), rs.getString("purpose"), rs.getString("ip_address"), rs.getString("request_id"));
        return new Stored(entry, rs.getInt("key_version"), rs.getString("previous"), rs.getString("hash"));
    }

    private static <T> List<T> list(Array array, Class<T[]> type) throws SQLException {
        return array == null ? null : Arrays.asList(type.cast(array.getArray()));
    }

    private static String limit(String text, int length) {
        return text == null || text.length() <= length ? text : text.substring(0, length);
    }

    private static String clientAddress() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes ? attributes.getRequest().getRemoteAddr() : null;
    }
}
