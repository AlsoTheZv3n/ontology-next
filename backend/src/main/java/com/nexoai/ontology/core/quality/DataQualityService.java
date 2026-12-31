package com.nexoai.ontology.core.quality;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Checks stored objects against rules that are softer than the property types: a write that breaks a rule
 * succeeds, the report shows it. A scan also finds objects that no longer fit their type because the type
 * changed. Scans run in the background.
 */
@Service
@RequiredArgsConstructor
public class DataQualityService implements JobHandler {

    public enum RuleType { REQUIRED, MIN_LENGTH, MAX_LENGTH, MIN, MAX, REGEX }

    /** @param value number for lengths and limits, pattern (RE2 syntax) for REGEX, null for REQUIRED */
    public record Rule(UUID id, String propertyName, RuleType ruleType, String value, String errorMessage, Instant createdAt) {}

    public record Issue(UUID objectId, List<Violation> violations) {}

    public enum Status { RUNNING, COMPLETED, FAILED }

    /** @param issues the first 1000 */
    public record Report(UUID id, String objectType, Status status, int totalObjects, int validObjects, BigDecimal qualityScore,
                         List<Issue> issues, String error, Instant createdAt) {}

    private static final int PAGE = 1000, MAX_ISSUES = 1000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final FieldVault vault;
    private final SchemaCatalog schema;
    private final JobQueue jobs;

    public List<Rule> rules(String objectType) {
        return jdbc.query("SELECT * FROM validation_rules WHERE object_type_id = ? AND is_active ORDER BY created_at, id",
                this::rule, schema.type(objectType).id());
    }

    public Rule addRule(String objectType, String property, RuleType type, String value, String errorMessage) {
        TypeDefinition definition = schema.type(objectType);
        definition.requireProperty(property);
        Rule rule = new Rule(UUID.randomUUID(), property, type, value, errorMessage, null);
        check(rule);
        jdbc.update("""
                INSERT INTO validation_rules (id, object_type_id, property_name, rule_type, rule_config, error_message)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                """, rule.id(), definition.id(), property, type.name(), mapper.createObjectNode().put("value", value).toString(), errorMessage);
        return jdbc.queryForObject("SELECT * FROM validation_rules WHERE id = ?", this::rule, rule.id());
    }

    public void deleteRule(String objectType, UUID id) {
        if (jdbc.update("DELETE FROM validation_rules WHERE id = ? AND object_type_id = ?", id, schema.type(objectType).id()) == 0) {
            throw OntologyException.notFound("Rule", id);
        }
    }

    public Optional<Report> latest(String objectType) {
        TypeDefinition type = schema.type(objectType);
        return jdbc.query("SELECT * FROM data_quality_reports WHERE object_type_id = ? ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> report(rs, type.name()), type.id()).stream().findFirst();
    }

    /** Starts a scan. The report is RUNNING until it is done. */
    public Report scan(String objectType) {
        TypeDefinition type = schema.type(objectType);
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO data_quality_reports (id, object_type_id, total_objects, valid_objects, quality_score, status) VALUES (?, ?, 0, 0, 0, 'RUNNING')
                """, id, type.id());
        jobs.enqueue(type(), Map.of("reportId", id, "objectType", type.name()));
        return latest(objectType).orElseThrow();
    }

    @Override
    public String type() {
        return "QUALITY_SCAN";
    }

    @Override
    public int maxAttempts() {
        return 3;
    }

    @Override
    public void handle(JsonNode payload) {
        TypeDefinition type = schema.type(payload.path("objectType").asString());
        List<Rule> rules = rules(type.name());
        List<Issue> issues = new ArrayList<>();
        int total = 0, valid = 0;
        record Row(UUID id, ObjectNode properties) {}
        UUID after = new UUID(0, 0);
        List<Row> page;
        do {
            page = jdbc.query("SELECT id, properties FROM ontology_objects WHERE object_type_id = ? AND deleted_at IS NULL AND id > ? ORDER BY id LIMIT " + PAGE,
                    (rs, i) -> new Row(rs.getObject(1, UUID.class), (ObjectNode) vault.read(rs.getString(2))), type.id(), after);
            for (Row row : page) {
                List<Violation> violations = violations(type, rules, row.properties());
                total++;
                if (violations.isEmpty()) valid++;
                else if (issues.size() < MAX_ISSUES) issues.add(new Issue(row.id(), violations));
                after = row.id();
            }
        } while (page.size() == PAGE);
        BigDecimal score = total == 0 ? BigDecimal.valueOf(100) : BigDecimal.valueOf(valid * 100L).divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
        jdbc.update("""
                UPDATE data_quality_reports SET status = 'COMPLETED', total_objects = ?, valid_objects = ?, quality_score = ?, issues = ?::jsonb
                 WHERE id = ?::uuid
                """, total, valid, score, mapper.writeValueAsString(issues), payload.path("reportId").asString());
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        jdbc.update("UPDATE data_quality_reports SET status = 'FAILED', error = left(?, 1000) WHERE id = ?::uuid", error, payload.path("reportId").asString());
    }

    static List<Violation> violations(TypeDefinition type, List<Rule> rules, ObjectNode properties) {
        List<Violation> violations = new ArrayList<>(PropertyValidator.apply(type, null, properties, false).violations());
        for (Rule rule : rules) {
            if (!holds(rule, properties.get(rule.propertyName()))) violations.add(new Violation(rule.propertyName(), rule.errorMessage()));
        }
        return violations;
    }

    /** Rules other than REQUIRED say nothing about a missing value. */
    static boolean holds(Rule rule, JsonNode value) {
        boolean missing = value == null || value.isNull() || value.isString() && value.stringValue().isBlank();
        if (rule.ruleType() == RuleType.REQUIRED) return !missing;
        if (missing) return true;
        int length = value.isContainer() ? value.size() : value.asString().length();
        return switch (rule.ruleType()) {
            case MIN_LENGTH -> length >= Integer.parseInt(rule.value());
            case MAX_LENGTH -> length <= Integer.parseInt(rule.value());
            case MIN -> value.isNumber() && value.decimalValue().compareTo(new BigDecimal(rule.value())) >= 0;
            case MAX -> value.isNumber() && value.decimalValue().compareTo(new BigDecimal(rule.value())) <= 0;
            case REGEX -> Pattern.matches(rule.value(), value.asString());
            case REQUIRED -> true;
        };
    }

    private static void check(Rule rule) {
        try {
            switch (rule.ruleType()) {
                case MIN_LENGTH, MAX_LENGTH -> Integer.parseInt(rule.value());
                case MIN, MAX -> new BigDecimal(rule.value());
                case REGEX -> Pattern.compile(rule.value());
                case REQUIRED -> { }
            }
        } catch (NumberFormatException | NullPointerException | PatternSyntaxException e) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, rule.ruleType() + " needs a valid value");
        }
    }

    private Rule rule(ResultSet rs, int row) throws SQLException {
        return new Rule(rs.getObject("id", UUID.class), rs.getString("property_name"), RuleType.valueOf(rs.getString("rule_type")),
                mapper.readTree(rs.getString("rule_config")).path("value").asString(null), rs.getString("error_message"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private Report report(ResultSet rs, String objectType) throws SQLException {
        return new Report(rs.getObject("id", UUID.class), objectType, Status.valueOf(rs.getString("status")), rs.getInt("total_objects"),
                rs.getInt("valid_objects"), rs.getBigDecimal("quality_score"), mapper.readValue(rs.getString("issues"), new TypeReference<>() {}),
                rs.getString("error"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
