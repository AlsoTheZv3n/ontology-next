package com.nexoai.ontology.core.observation;

import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.SourceInfo;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectLabel;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQuery.Operator;
import com.nexoai.ontology.core.object.PropertySql;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/** Finds objects by their properties and by the last values of their metrics. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class Screener {

    public enum Measure {
        /** The last value. */
        VALUE,
        /** Change of the last value against the one a year earlier, in percent. */
        CHANGE
    }

    /** @param frequency null for the one of the metric; if it has none, annual values and those at a moment count */
    public record Column(String metric, Measure measure, Frequency frequency) {
        public Column {
            measure = measure == null ? Measure.VALUE : measure;
        }
    }

    public record Condition(Column column, Operator operator, BigDecimal value) {}

    /**
     * @param columns values to show; those of conditions and of the order are added
     * @param sortBy  null for the order of the first column
     */
    public record Request(String objectType, List<Filter> filters, List<Condition> conditions, List<Column> columns, Column sortBy, boolean descending,
                          int limit, int offset) {}

    /**
     * @param value null if there is none
     * @param base  for {@link Measure#CHANGE}, the value a year earlier
     * @param stale the value is older than it should be
     */
    public record Cell(BigDecimal value, Instant start, Instant end, String unit, String currency, String source, String reference, BigDecimal base, Instant baseEnd,
                       boolean stale) {}

    /** @param cells one per column */
    public record Row(UUID id, String label, JsonNode properties, List<Cell> cells) {}

    /** @param currencies of the amounts; they are compared as numbers and not converted */
    public record Result(List<Column> columns, List<Row> rows, long totalCount, Set<String> currencies) {}

    public static final int MAX_ROWS = 200;
    private static final int MAX_COLUMNS = 10;

    private final SchemaCatalog schema;
    private final MetricCatalog metrics;
    private final DataSourceStore sources;
    private final JdbcTemplate jdbc;
    private final FieldVault vault;
    private final Clock clock;

    /** @param rows see {@link com.nexoai.ontology.core.object.ObjectQueryService} */
    public Result screen(Request r, String rows) {
        TypeDefinition type = schema.type(r.objectType());
        List<Condition> conditions = r.conditions() == null ? List.of() : r.conditions();
        Set<Column> all = new LinkedHashSet<>(r.columns() == null ? List.of() : r.columns());
        conditions.forEach(c -> all.add(c.column()));
        if (r.sortBy() != null) all.add(r.sortBy());
        List<Column> columns = List.copyOf(all);
        if (columns.size() > MAX_COLUMNS) throw invalid("At most " + MAX_COLUMNS + " columns can be used at once");
        Map<String, MetricCatalog.Entry> known = metrics.of(type.name()).stream().collect(Collectors.toMap(MetricCatalog.Entry::name, m -> m));
        for (Column column : columns) {
            if (!known.containsKey(column.metric())) throw invalid(type.name() + " has no metric " + column.metric());
        }

        List<Object> parameters = new ArrayList<>();
        StringBuilder joins = new StringBuilder(), selected = new StringBuilder(), where = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            Column column = columns.get(i);
            MetricCatalog.Entry metric = known.get(column.metric());
            join(joins, parameters, "v" + i, metric, column.frequency() == null ? metric.metric().frequency() : column.frequency(), null);
            if (column.measure() == Measure.CHANGE) join(joins, parameters, "b" + i, metric, null, "v" + i);
            for (String field : List.of("value", "starts_at", "ends_at", "unit", "currency", "source", "reference", "frequency")) {
                selected.append(", v").append(i).append('.').append(field).append(" AS v").append(i).append('_').append(field);
            }
            if (column.measure() == Measure.CHANGE) selected.append(", b").append(i).append(".value AS b").append(i).append("_value, b").append(i).append(".ends_at AS b").append(i).append("_ends_at");
        }
        parameters.add(type.id());
        where.append(" WHERE o.object_type_id = ? AND o.deleted_at IS NULL").append(PropertySql.where(type, r.filters() == null ? List.of() : r.filters(), parameters, vault));
        for (Condition c : conditions) {
            if (c.value() == null) throw invalid("A condition needs a value");
            where.append(" AND ").append(expression(columns, c.column())).append(switch (c.operator()) {
                case GREATER_THAN -> " > ?";
                case GREATER_OR_EQUAL -> " >= ?";
                case LESS_THAN -> " < ?";
                case LESS_OR_EQUAL -> " <= ?";
                case EQUALS -> " = ?";
                default -> throw invalid("Values can be compared with GREATER_THAN, GREATER_OR_EQUAL, LESS_THAN, LESS_OR_EQUAL and EQUALS");
            });
            parameters.add(c.value());
        }
        String from = " FROM ontology_objects o" + joins + where + rows;
        long total = jdbc.queryForObject("SELECT count(*)" + from, Long.class, parameters.toArray());
        String order = columns.isEmpty() ? "" : expression(columns, r.sortBy() == null ? columns.getFirst() : r.sortBy()) + (r.descending() ? " DESC" : " ASC") + " NULLS LAST, ";
        parameters.add(Math.clamp(r.limit(), 1, MAX_ROWS));
        parameters.add(Math.max(0, r.offset()));

        Instant now = clock.instant();
        Set<String> overdue = overdueSources(now), currencies = new TreeSet<>();
        List<Row> found = jdbc.query("SELECT o.id, o.properties" + selected + from + " ORDER BY " + order + "o.id LIMIT ? OFFSET ?", (rs, n) -> {
            List<Cell> cells = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) {
                Cell cell = cell(rs, "v" + i + "_", columns.get(i).measure() == Measure.CHANGE ? "b" + i + "_" : null, overdue, now);
                if (cell.currency() != null) currencies.add(cell.currency());
                cells.add(cell);
            }
            JsonNode properties = vault.read(rs.getString("properties"));
            return new Row(rs.getObject("id", UUID.class), ObjectLabel.of(properties, type.name()), properties, cells);
        }, parameters.toArray());
        return new Result(columns, found, total, currencies);
    }

    /** Joins the last value of a metric, or the one a year before the value {@code yearBefore}. */
    private static void join(StringBuilder sql, List<Object> parameters, String alias, MetricCatalog.Entry metric, Frequency frequency, String yearBefore) {
        sql.append("""
                 LEFT JOIN LATERAL (SELECT x.*, d.api_name AS source FROM observations x LEFT JOIN data_source_definitions d ON d.id = x.data_source_id
                 WHERE x.object_id = o.id AND x.superseded_at IS NULL AND x.metric_id = ?
                """);
        parameters.add(metric.id());
        if (yearBefore != null) {
            sql.append(" AND x.frequency IS NOT DISTINCT FROM ").append(yearBefore).append(".frequency AND x.currency IS NOT DISTINCT FROM ").append(yearBefore)
                    .append(".currency AND x.ends_at BETWEEN ").append(yearBefore).append(".ends_at - interval '380 days' AND ").append(yearBefore)
                    .append(".ends_at - interval '350 days' ORDER BY abs(extract(epoch FROM ").append(yearBefore).append(".ends_at - interval '365 days' - x.ends_at)), ");
        } else {
            if (frequency != null) {
                sql.append(" AND x.frequency = ?");
                parameters.add(frequency.name());
            } else {
                sql.append(" AND (x.frequency = 'YEARLY' OR x.starts_at IS NULL)");
            }
            sql.append(" ORDER BY x.ends_at DESC, ");
        }
        sql.append("(x.data_source_id IS NOT NULL), d.priority, x.known_from DESC, x.id LIMIT 1) ").append(alias).append(" ON TRUE");
    }

    private static String expression(List<Column> columns, Column column) {
        int i = columns.indexOf(column);
        return column.measure() == Measure.VALUE ? "v" + i + ".value" : "round((v" + i + ".value - b" + i + ".value) * 100 / NULLIF(abs(b" + i + ".value), 0), 2)";
    }

    private static Cell cell(ResultSet rs, String v, String b, Set<String> overdue, Instant now) throws SQLException {
        BigDecimal value = rs.getBigDecimal(v + "value"), base = b == null ? null : rs.getBigDecimal(b + "value");
        Instant end = instant(rs, v + "ends_at");
        if (value == null) return new Cell(null, null, null, null, null, null, null, null, null, false);
        String frequency = rs.getString(v + "frequency"), source = rs.getString(v + "source");
        boolean stale = Freshness.isStale(new Observation(null, end, value, null, null, frequency == null ? null : Frequency.valueOf(frequency), source, null, null, null, null), overdue, now);
        BigDecimal shown = b == null ? value : base == null || base.signum() == 0 ? null
                : value.subtract(base).multiply(BigDecimal.valueOf(100)).divide(base.abs(), 2, java.math.RoundingMode.HALF_UP);
        return new Cell(shown, instant(rs, v + "starts_at"), end, b == null ? rs.getString(v + "unit") : "%", rs.getString(v + "currency"), source, rs.getString(v + "reference"),
                base, b == null ? null : instant(rs, b + "ends_at"), stale);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    Set<String> overdueSources(Instant now) {
        return sources.all().stream().map(s -> SourceInfo.of(s, now)).filter(SourceInfo::overdue).map(SourceInfo::name).collect(Collectors.toSet());
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
