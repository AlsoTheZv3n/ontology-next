package com.nexoai.ontology.core.cohort;

import com.nexoai.ontology.core.cohort.CohortDefinition.Criterion;
import com.nexoai.ontology.core.cohort.CohortDefinition.Kind;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/** Finds the patients of a cohort in the types of the FHIR template (docs/templates/fhir.md). */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CohortQuery {

    /** A code of the data that a criterion covers. */
    public record Code(String system, String code, String display) {}

    /**
     * @param population  all patients that the reader sees
     * @param codes       codes of the data that each criterion covers, in the order of the criteria
     * @param fingerprint the same for the same patients
     */
    public record Outcome(int patients, int population, List<List<Code>> codes, String fingerprint) {}

    /** What a kind of criterion reads, and which entries do not count at all. */
    private record Source(String type, String link, String date, String active, String ignored) {}

    public static final String PATIENT = "Patient";
    private static final String CONCEPT = "Concept", NARROWER = "narrower_than", CODE = "code", BIRTH_YEAR = "birthYear", SEX = "sex";
    private static final Map<Kind, Source> SOURCES = Map.of(
            Kind.CONDITION, new Source("Condition", "condition_of", "coalesce(o.properties->>'onsetDate', o.properties->>'recordedDate')",
                    "coalesce(o.properties->>'clinicalStatus', 'active') IN ('active', 'recurrence', 'relapse')", "coalesce(o.properties->>'verificationStatus', '') IN ('refuted', 'entered-in-error')"),
            Kind.MEDICATION, new Source("MedicationRequest", "prescribed_to", "o.properties->>'prescribedOn'",
                    "coalesce(o.properties->>'status', 'active') = 'active'", "coalesce(o.properties->>'status', '') IN ('cancelled', 'draft', 'entered-in-error')"));
    /** Systems in which a more specific code starts with the more general one: ICD-10 and ATC, also by their OID. */
    private static final String TEXTUAL = "icd-10|/atc|^urn:oid:2\\.16\\.840\\.1\\.113883\\.6\\.(3|73|90)$";

    private final SchemaCatalog schema;
    private final MetricCatalog metrics;
    private final JdbcTemplate jdbc;

    /** Types that a definition reads, for the check of what somebody may see. */
    public List<TypeDefinition> types(CohortDefinition definition) {
        List<TypeDefinition> types = new ArrayList<>(List.of(type(PATIENT)));
        definition.criteria().stream().map(c -> SOURCES.get(c.kind())).filter(s -> s != null).distinct().forEach(s -> types.add(type(s.type())));
        return types;
    }

    private TypeDefinition type(String name) {
        return schema.findType(name).orElseThrow(() -> CohortDefinition.invalid("This workspace has no type " + name + ". Install the template fhir first"));
    }

    /** Properties of the patient that a criterion reads. */
    public static List<String> properties(CohortDefinition definition) {
        List<String> names = new ArrayList<>();
        if (definition.criteria().stream().anyMatch(c -> c.kind() == Kind.AGE)) names.add(BIRTH_YEAR);
        if (definition.criteria().stream().anyMatch(c -> c.kind() == Kind.SEX)) names.add(SEX);
        return names;
    }

    /**
     * @param asOf the day that ages and periods refer to. What happened later does not count
     * @param rows see {@link com.nexoai.ontology.core.object.ObjectQueryService}
     */
    public Outcome count(CohortDefinition definition, LocalDate asOf, String rows) {
        List<Object> parameters = new ArrayList<>();
        String from = patients(definition, asOf, rows, parameters);
        List<List<Code>> codes = definition.criteria().stream().map(c -> c.codes() == null ? List.<Code>of() : codes(c)).toList();
        int population = jdbc.queryForObject("SELECT count(*) FROM ontology_objects o WHERE o.object_type_id = ? AND o.deleted_at IS NULL" + rows, Integer.class, type(PATIENT).id());
        return jdbc.queryForObject("SELECT count(*), encode(sha256(convert_to(coalesce(string_agg(p.id::text, ',' ORDER BY p.id), ''), 'UTF8')), 'hex')" + from,
                (rs, i) -> new Outcome(rs.getInt(1), population, codes, rs.getString(2)), parameters.toArray());
    }

    public List<UUID> members(CohortDefinition definition, LocalDate asOf, String rows, int limit, int offset) {
        List<Object> parameters = new ArrayList<>();
        String from = patients(definition, asOf, rows, parameters);
        parameters.add(limit);
        parameters.add(offset);
        return jdbc.queryForList("SELECT p.id" + from + " ORDER BY p.id LIMIT ? OFFSET ?", UUID.class, parameters.toArray());
    }

    private String patients(CohortDefinition definition, LocalDate asOf, String rows, List<Object> parameters) {
        StringBuilder sql = new StringBuilder(" FROM (SELECT o.id, o.properties FROM ontology_objects o WHERE o.object_type_id = ? AND o.deleted_at IS NULL").append(rows).append(") p WHERE TRUE");
        parameters.add(type(PATIENT).id());
        for (Criterion c : definition.criteria()) {
            sql.append(" AND ").append(switch (c.kind()) {
                case CONDITION, MEDICATION -> related(c, SOURCES.get(c.kind()), asOf, rows, parameters);
                case VALUE -> value(c, asOf, parameters);
                case AGE -> age(c, asOf, parameters);
                case SEX -> {
                    parameters.add(c.values().toArray(String[]::new));
                    yield "p.properties->>'" + SEX + "' = ANY(?)";
                }
            });
        }
        return sql.toString();
    }

    private String related(Criterion c, Source source, LocalDate asOf, String rows, List<Object> parameters) {
        // IS TRUE keeps PostgreSQL from looking for each patient again: the patients with such an entry are found once
        StringBuilder sql = new StringBuilder("(p.id IN (SELECT l.target_id FROM object_links l JOIN ontology_objects o ON o.id = l.source_id AND o.deleted_at IS NULL")
                .append(" WHERE l.link_type_id = ? AND o.object_type_id = ? AND NOT (").append(source.ignored()).append(")");
        parameters.add(link(source.link()).id());
        parameters.add(type(source.type()).id());
        String date = source.date();
        // The dates are text of the form 2026-12-31, which sorts by time
        if (c.withinMonths() == null) {
            sql.append(" AND coalesce(").append(date).append(", '') <= ?");
        } else {
            sql.append(" AND ").append(date).append(" > ? AND ").append(date).append(" <= ?");
            parameters.add(asOf.minusMonths(c.withinMonths()).toString());
        }
        parameters.add(asOf.toString());
        if (Boolean.TRUE.equals(c.active())) sql.append(" AND ").append(source.active());
        return sql.append(" AND ").append(code(c, parameters)).append(rows).append(c.without() ? ")) IS NOT TRUE" : ")) IS TRUE").toString();
    }

    /** Whether the code of {@code o} is one of those of the criterion, or a more specific one. */
    private String code(Criterion c, List<Object> parameters) {
        String system = "(o.properties->'" + CODE + "'->>'system')", code = "(o.properties->'" + CODE + "'->>'code')";
        StringBuilder sql = new StringBuilder("(").append(code).append(" = ANY(?)");
        parameters.add(c.codes().toArray(String[]::new));
        if (c.withSubcodes()) {
            sql.append(" OR (").append(system).append(" IS NULL OR ").append(system).append(" ~* ?) AND replace(").append(code).append(", '.', '') LIKE ANY(?)");
            parameters.add(TEXTUAL);
            parameters.add(prefixes(c));
            List<Code> narrower = codes(c);
            if (!narrower.isEmpty()) {
                sql.append(" OR coalesce(").append(system).append(", '') || '|' || ").append(code).append(" = ANY(?)");
                parameters.add(narrower.stream().map(n -> (n.system() == null ? "" : n.system()) + "|" + n.code()).toArray(String[]::new));
            }
        }
        sql.append(')');
        if (c.system() != null) {
            sql.append(" AND ").append(system).append(" = ?");
            parameters.add(c.system());
        }
        return sql.toString();
    }

    private static String[] prefixes(Criterion c) {
        return c.codes().stream().map(code -> code.replace(".", "") + "%").toArray(String[]::new);
    }

    /** The codes of the criterion that occur in the data, and below them what the links {@code narrower_than} and the text of the codes say. */
    private List<Code> codes(Criterion c) {
        TypeDefinition concept = schema.findType(CONCEPT).orElse(null);
        if (concept == null) return List.of();
        LinkDefinition narrower = schema.links().stream().filter(l -> l.name().equals(NARROWER)).findFirst().orElse(null);
        List<Object> parameters = new ArrayList<>(List.of(concept.id(), c.codes().toArray(String[]::new), c.withSubcodes(), TEXTUAL, prefixes(c)));
        String system = c.system() == null ? "" : " AND o.properties->>'system' = ?";
        if (c.system() != null) parameters.add(c.system());
        String start = "SELECT o.id, o.properties FROM ontology_objects o WHERE o.object_type_id = ? AND o.deleted_at IS NULL AND (o.properties->>'code' = ANY(?) OR ? AND o.properties->>'system' ~* ?"
                + " AND replace(o.properties->>'code', '.', '') LIKE ANY(?))" + system;
        String below = "";
        if (narrower != null && c.withSubcodes()) {
            below = " UNION SELECT o.id, o.properties FROM found f JOIN object_links l ON l.target_id = f.id AND l.link_type_id = ? JOIN ontology_objects o ON o.id = l.source_id AND o.deleted_at IS NULL";
            parameters.add(narrower.id());
        }
        return jdbc.query("WITH RECURSIVE found(id, properties) AS (" + start + below + ") SELECT DISTINCT properties->>'system' AS system, properties->>'code' AS code, properties->>'display' AS display FROM found ORDER BY code, system",
                (rs, i) -> new Code(rs.getString("system"), rs.getString("code"), rs.getString("display")), parameters.toArray());
    }

    private LinkDefinition link(String name) {
        return schema.links().stream().filter(l -> l.name().equals(name)).findFirst()
                .orElseThrow(() -> CohortDefinition.invalid("This workspace has no link type " + name + ". Install the template fhir first"));
    }

    private String value(Criterion c, LocalDate asOf, List<Object> parameters) {
        MetricCatalog.Entry metric = metrics.of(PATIENT).stream().filter(m -> m.name().equals(c.metric())).findFirst()
                .orElseThrow(() -> CohortDefinition.invalid("Patients have no metric " + c.metric()));
        List<Object> own = new ArrayList<>(List.of(metric.id()));
        StringBuilder last = new StringBuilder("FROM observations x LEFT JOIN data_source_definitions d ON d.id = x.data_source_id WHERE x.object_id = p.id AND x.metric_id = ? AND x.superseded_at IS NULL");
        last.append(" AND x.ends_at < ?");
        own.add(asOf.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        if (c.withinMonths() != null) {
            last.append(" AND x.ends_at >= ?");
            own.add(asOf.minusMonths(c.withinMonths()).plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (c.unit() != null) {
            last.append(" AND x.unit = ?");
            own.add(c.unit());
        } else if (c.operator() != null) {
            requireOneUnit(metric);
        }
        parameters.addAll(own);
        if (c.operator() == null) return (c.without() ? "NOT " : "") + "EXISTS (SELECT 1 " + last + ")";
        parameters.add(c.value());
        return "(SELECT x.value " + last + " ORDER BY x.ends_at DESC, (x.data_source_id IS NOT NULL), d.priority, x.known_from DESC, x.id LIMIT 1) " + switch (c.operator()) {
            case GREATER_THAN -> ">";
            case GREATER_OR_EQUAL -> ">=";
            case LESS_THAN -> "<";
            case LESS_OR_EQUAL -> "<=";
            default -> "=";
        } + " ?";
    }

    /** 53 mmol/mol is not more than 7 %. */
    private void requireOneUnit(MetricCatalog.Entry metric) {
        List<String> units = jdbc.queryForList("SELECT DISTINCT x.unit FROM observations x WHERE x.metric_id = ? AND x.superseded_at IS NULL AND x.unit IS NOT NULL", String.class, metric.id());
        if (units.size() > 1) throw CohortDefinition.invalid("The values of " + metric.name() + " are in different units: " + String.join(", ", new TreeSet<>(units)) + ". Say which one is meant");
    }

    private static String age(Criterion c, LocalDate asOf, List<Object> parameters) {
        // The date of birth is encrypted, so the year has to do
        String age = "(? - (p.properties->>'" + BIRTH_YEAR + "')::int)";
        List<String> conditions = new ArrayList<>();
        if (c.from() != null) {
            conditions.add(age + " >= ?");
            parameters.addAll(List.of(asOf.getYear(), c.from()));
        }
        if (c.to() != null) {
            conditions.add(age + " <= ?");
            parameters.addAll(List.of(asOf.getYear(), c.to()));
        }
        return conditions.stream().collect(Collectors.joining(" AND ", "(", ")"));
    }
}
