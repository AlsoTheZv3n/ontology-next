package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.cohort.CohortDefinition;
import com.nexoai.ontology.core.cohort.CohortDefinition.Kind;
import com.nexoai.ontology.core.cohort.CohortQuery;
import com.nexoai.ontology.core.cohort.CohortService;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.security.Permission;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.core.agent.ToolArguments.invalid;
import static com.nexoai.ontology.core.agent.ToolArguments.optionalText;

/** Counting patients by criteria. The agent gets numbers, not the patients. */
@Component
@RequiredArgsConstructor
class CohortToolset implements AgentToolset {

    private final CohortService cohorts;
    private final SchemaCatalog schema;
    private final ObjectMapper mapper;

    @Override
    public List<AgentTool> tools() {
        return List.of(AgentTool.of("countPatients", "Counts the patients who meet all of some criteria. Use it for every question of the form \"how many patients …\", and state in the answer the"
                        + " criteria and the day that the result names. Examples: diabetes type 2 is {kind: CONDITION, codes: [E11]}; no metformin is {kind: MEDICATION, codes: [A10BA02], absent: true};"
                        + " last HbA1c above 7 % within a year is {kind: VALUE, metric: loinc_4548-4, operator: GREATER_THAN, value: 7, withinMonths: 12}.",
                Permission.COHORTS_RUN, ToolSchema.object().property("criteria", Map.of("type", "array", "description", "All of them have to be met", "items", Map.of("type", "object", "required", List.of("kind"),
                                "properties", criterion()))).optional("asOf", "string", "Day that ages and periods refer to, such as 2025-12-31; default today"), (a, s) -> count(a)));
    }

    @Override
    public boolean relevant() {
        return schema.findType(CohortQuery.PATIENT).isPresent();
    }

    private static Map<String, Object> criterion() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", Map.of("type", "string", "enum", Arrays.stream(Kind.values()).map(Enum::name).toList()));
        p.put("codes", Map.of("type", "array", "items", Map.of("type", "string"), "description", "CONDITION, MEDICATION: codes such as those of ICD-10 or ATC; one has to match. More specific codes count as well"));
        p.put("subcodes", Map.of("type", "boolean", "description", "false: only these codes themselves"));
        p.put("active", Map.of("type", "boolean", "description", "CONDITION, MEDICATION: only what is not over"));
        p.put("metric", Map.of("type", "string", "description", "VALUE: name of the metric from getSchema"));
        p.put("operator", Map.of("type", "string", "enum", List.of("GREATER_THAN", "GREATER_OR_EQUAL", "LESS_THAN", "LESS_OR_EQUAL", "EQUALS")));
        p.put("value", Map.of("type", "number", "description", "VALUE: the last value is compared with it"));
        p.put("unit", Map.of("type", "string", "description", "VALUE: needed if a metric has values in several units"));
        p.put("from", Map.of("type", "integer", "description", "AGE in years"));
        p.put("to", Map.of("type", "integer", "description", "AGE in years, included"));
        p.put("values", Map.of("type", "array", "items", Map.of("type", "string"), "description", "SEX: male, female, other or unknown"));
        p.put("withinMonths", Map.of("type", "integer", "description", "CONDITION, MEDICATION, VALUE: only what happened in the last months"));
        p.put("absent", Map.of("type", "boolean", "description", "true: patients without such a condition, medication or value"));
        return p;
    }

    private Object count(JsonNode a) {
        CohortService.Run run = cohorts.run(null, definition(a), day(a));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("patients", run.patients() == null ? "fewer than " + run.fewerThan() : run.patients());
        result.put("ofAllPatients", run.population());
        result.put("criteria", run.criteria());
        result.put("asOf", run.asOf());
        result.put("codes", run.codes().stream().map(codes -> codes.stream().limit(20).map(c -> c.code() + (c.display() == null ? "" : " " + c.display())).toList()).toList());
        return result;
    }

    private CohortDefinition definition(JsonNode a) {
        try {
            return mapper.treeToValue(mapper.createObjectNode().set("criteria", a.path("criteria")), CohortDefinition.class);
        } catch (JacksonException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof OntologyException problem) throw problem;
            }
            throw invalid("The criteria cannot be read: " + e.getOriginalMessage());
        }
    }

    private static LocalDate day(JsonNode a) {
        String text = optionalText(a, "asOf");
        try {
            return text == null ? null : LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw invalid("asOf has to be a day such as 2025-12-31");
        }
    }
}
