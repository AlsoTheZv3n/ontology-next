package com.nexoai.ontology.functions;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class FunctionIT extends IntegrationTest {

    private TestTenant tenant;
    private Workspace w;
    private Api api;
    private String type;

    @BeforeEach
    void person() {
        tenant = newTenant();
        api = tenant.api();
        w = new Workspace(api);
        type = w.type("Person", "name:STRING*", "weight:DECIMAL", "height:DECIMAL", "bmi:DECIMAL", "group:STRING");
        function("bodyMassIndex", List.of("weight", "height"), "round(weight / (height * height), 1)").expect(200);
    }

    private Api.Response function(String name, List<String> parameters, String expression) {
        return api.put("/api/v1/functions/" + name, Map.of("parameters", parameters, "expression", expression));
    }

    private Api.Response formula(String property, String formula) {
        String id = api.get("/api/v1/ontology/object-types/" + type).expect(200).json().path("properties").valueStream().filter(p -> p.path("apiName").asString().equals(property)).findFirst().orElseThrow().path("id").asString();
        Map<String, Object> body = new HashMap<>();
        body.put("formula", formula);
        return api.put("/api/v1/ontology/object-types/" + type + "/properties/" + id + "/formula", body);
    }

    private List<JsonNode> executions(String formula) {
        return api.get("/api/v1/functions/executions?formula=" + formula).expect(200).json().valueStream().toList();
    }

    private void calculated() {
        eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type = 'RECOMPUTE'", Long.class, tenant.id()) == 0);
    }

    @Test
    void a_computed_property_follows_the_others() {
        String before = w.object("Person", Map.of("name", "Ann", "weight", 80, "height", 2));
        formula("bmi", "bodyMassIndex(weight, height)").expect(204);
        calculated();
        assertThat(w.get(before).at("/properties/bmi").decimalValue()).as("objects from before").isEqualByComparingTo("20");
        assertThat(api.get("/api/v1/lineage/" + before + "/bmi").expect(200).json().at("/0/sourceType").asString()).isEqualTo("SYSTEM");

        String id = w.object("Person", Map.of("name", "Bea", "weight", 81, "height", 1.8));
        assertThat(w.get(id).at("/properties/bmi").decimalValue()).isEqualByComparingTo("25");
        api.patch("/api/v1/objects/" + id, Map.of("weight", 97.2)).expect(200);
        assertThat(w.get(id).at("/properties/bmi").decimalValue()).isEqualByComparingTo("30");
        assertThat(w.search("Person", "filter: {property: \"bmi\", operator: GREATER_THAN, value: 25}").path("totalCount").asInt()).as("the result is stored").isEqualTo(1);

        // Nobody else writes it, but writing back what was read is no problem
        assertThat(api.patch("/api/v1/objects/" + id, Map.of("bmi", 22)).expect(422).body()).contains("bmi", "is calculated by a formula");
        Map<String, Object> read = new HashMap<>(Map.of("name", "Bea B.", "bmi", w.get(id).at("/properties/bmi").decimalValue()));
        assertThat(api.patch("/api/v1/objects/" + id, read).expect(200).json().at("/properties/name").asString()).isEqualTo("Bea B.");

        // A formula that fails gives no value, and the object is written
        String flat = w.object("Person", Map.of("name", "Cid", "weight", 80, "height", 0));
        assertThat(w.get(flat).path("properties").has("bmi")).isFalse();
        JsonNode failure = executions("Person.bmi").getFirst();
        assertThat(failure.path("ok").asBoolean()).isFalse();
        assertThat(failure.path("error").asString()).isEqualTo("bodyMassIndex(): Division by zero");
        assertThat(failure.path("objectId").asString()).isEqualTo(flat);

        // Another formula, another value
        function("bodyMassIndex", List.of("weight", "height"), "round(weight / (height * height))").expect(200);
        formula("bmi", "bodyMassIndex(weight, height) + 1").expect(204);
        calculated();
        assertThat(w.get(before).at("/properties/bmi").decimalValue()).isEqualByComparingTo("21");
        formula("bmi", null).expect(204);
        api.patch("/api/v1/objects/" + before, Map.of("bmi", 1)).expect(200);
    }

    @Test
    void every_execution_is_recorded() {
        formula("bmi", "bodyMassIndex(weight, height)").expect(204);
        calculated();
        JsonNode loaded = api.post("/api/v1/objects/batch", Map.of("items", IntStream.range(0, 100).mapToObj(i ->
                Map.of("objectType", "Person", "externalId", "p" + i, "properties", Map.of("name", "P" + i, "weight", 60 + i, "height", i % 10 == 0 ? 0 : 1.8))).toList())).expect(200).json();
        assertThat(loaded.path("created").asInt()).isEqualTo(100);
        List<JsonNode> entries = executions("Person.bmi");
        assertThat(entries.stream().mapToInt(e -> e.path("executions").asInt()).sum()).isEqualTo(100);
        assertThat(entries.stream().filter(e -> !e.path("ok").asBoolean()).mapToInt(e -> e.path("executions").asInt()).sum()).isEqualTo(10);
        assertThat(entries).allSatisfy(e -> {
            assertThat(e.path("usedIn").asString()).isEqualTo("PROPERTY");
            assertThat(e.path("totalMicros").asLong()).isPositive();
            assertThat(e.path("maxMicros").asLong()).isLessThanOrEqualTo(e.path("totalMicros").asLong());
            assertThat(e.path("executedBy").asString()).isEqualTo(tenant.email());
        });
        assertThat(api.post("/api/v1/functions/evaluate", Map.of("expression", "bodyMassIndex(a, 2)", "input", Map.of("a", 80))).expect(200).json().path("value").asInt()).isEqualTo(20);
        assertThat(api.post("/api/v1/functions/evaluate", Map.of("expression", "1 / 0")).expect(422).body()).contains("Division by zero");
        assertThat(executions("test").stream().map(e -> e.path("ok").asBoolean())).containsExactly(false, true);
        assertThat(newTenant().api().get("/api/v1/functions/executions").expect(200).json().size()).isZero();
        newUser(tenant, Role.MEMBER).put("/api/v1/functions/x", Map.of("expression", "1")).expect(403);
    }

    @Test
    void a_workflow_calls_a_function() {
        String workflow = api.post("/api/v1/workflows", Map.of("name", "Check", "trigger", Map.of("type", "OBJECT_CREATED", "objectType", "Person"), "steps", List.of(
                Map.of("type", "FUNCTION", "name", "index", "function", "bodyMassIndex", "input", Map.of("weight", "${trigger.object.properties.weight}", "height", "${trigger.object.properties.height}")),
                Map.of("type", "LOG", "message", "${steps.index}")))).expect(201).json().path("id").asString();
        w.object("Person", Map.of("name", "Ann", "weight", 80, "height", 2));
        String runs = "/api/v1/workflows/" + workflow + "/runs";
        eventually(() -> api.get(runs).json().at("/0/status").asString("").equals("COMPLETED"));
        JsonNode run = api.get(runs).json().get(0);
        assertThat(run.at("/results/0/output").decimalValue()).isEqualByComparingTo("20");
        JsonNode entry = executions("bodyMassIndex").getFirst();
        assertThat(entry.path("usedIn").asString()).isEqualTo("WORKFLOW");
        assertThat(entry.path("runId")).isEqualTo(run.path("id"));

        w.object("Person", Map.of("name", "Bea", "weight", 80, "height", 0));
        eventually(() -> api.get(runs).json().at("/0/status").asString("").equals("FAILED"));
        assertThat(executions("bodyMassIndex").getFirst().path("ok").asBoolean()).isFalse();

        assertThat(api.delete("/api/v1/functions/bodyMassIndex").expect(409).body()).contains("the workflow Check");
        for (Map<String, Object> wrong : List.of(Map.<String, Object>of("type", "FUNCTION"), Map.<String, Object>of("type", "FUNCTION", "function", "none"),
                Map.<String, Object>of("type", "FUNCTION", "function", "bodyMassIndex", "input", Map.of("size", 1)))) {
            assertThat(api.post("/api/v1/workflows", Map.of("name", "Wrong", "trigger", Map.of("type", "MANUAL"), "steps", List.of(wrong))).status()).isIn(404, 422);
        }
    }

    @Test
    void what_does_not_fit_is_refused() {
        assertThat(formula("bmi", "weight / size").expect(422).body()).contains("has no property 'size'");
        assertThat(formula("bmi", "weight +").expect(422).body()).contains("ends too early");
        assertThat(formula("bmi", "daysBetween(\"2020-01-01\", today())").expect(422).body()).contains("cannot depend on the current day");
        assertThat(formula("name", "\"x\"").expect(422).body()).contains("is required");
        assertThat(formula("bmi", "bmi + 1").expect(422).body()).contains("calculated itself");
        assertThat(formula("bmi", "length($)").expect(422).body()).contains("Name the properties");
        formula("bmi", "bodyMassIndex(weight, height)").expect(204);
        assertThat(formula("group", "text(bmi)").expect(422).body()).contains("bmi is calculated itself");
        assertThat(function("bodyMassIndex", List.of("weight"), "weight").expect(422).body()).contains("The formula of Person.bmi would no longer work");
        assertThat(api.delete("/api/v1/functions/bodyMassIndex").expect(409).body()).contains("Person.bmi");
        assertThat(function("round", List.of(), "1").expect(422).body()).contains("exists already");
        assertThat(function("f", List.of("a"), "a + b").expect(422).body()).contains("b is no parameter");
        assertThat(function("g", List.of("a"), "bodyMassIndex(a, a)").expect(422).body()).as("functions do not call each other, so they cannot go round in circles").contains("There is no function bodyMassIndex");
        String weight = api.get("/api/v1/ontology/object-types/" + type).json().path("properties").valueStream().filter(p -> p.path("apiName").asString().equals("weight")).findFirst().orElseThrow().path("id").asString();
        assertThat(api.delete("/api/v1/ontology/object-types/" + type + "/properties/" + weight).expect(409).body()).contains("The formula of bmi reads this property");
    }

    @Test
    void what_is_calculated_from_protected_values_is_protected() {
        api.put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        List<JsonNode> properties = api.get("/api/v1/ontology/object-types/" + type).json().path("properties").valueStream().toList();
        for (JsonNode p : properties) {
            if (List.of("weight", "height").contains(p.path("apiName").asString())) api.put("/api/v1/ontology/object-types/" + type + "/properties/" + p.path("id").asString() + "/sensitivity", Map.of("sensitivity", "CLINICAL")).expect(200);
            if (p.path("apiName").asString().equals("name")) api.put("/api/v1/ontology/object-types/" + type + "/properties/" + p.path("id").asString() + "/sensitivity", Map.of("sensitivity", "IDENTIFYING")).expect(200);
        }
        assertThat(formula("bmi", "bodyMassIndex(weight, height)").expect(422).body()).contains("is CLINICAL, so bmi has to be as well");
        assertThat(formula("group", "name + weight").expect(422).body()).contains("cannot read what names a person");
        String bmi = properties.stream().filter(p -> p.path("apiName").asString().equals("bmi")).findFirst().orElseThrow().path("id").asString();
        api.put("/api/v1/ontology/object-types/" + type + "/properties/" + bmi + "/sensitivity", Map.of("sensitivity", "CLINICAL")).expect(200);
        formula("bmi", "number(\"secret \" + weight)").expect(204);
        w.object("Person", Map.of("name", "Ann", "weight", 81.5));
        assertThat(executions("Person.bmi").getFirst().path("error").asString()).startsWith("The formula does not work for this object").doesNotContain("81.5");
    }

    @Test
    void the_schema_takes_its_formulas_along() {
        formula("bmi", "bodyMassIndex(weight, height)").expect(204);
        JsonNode schema = api.get("/api/v1/ontology/schema").expect(200).json();
        assertThat(schema.at("/formulas/Person/bmi").asString()).isEqualTo("bodyMassIndex(weight, height)");
        assertThat(schema.at("/functions/0/name").asString()).isEqualTo("bodyMassIndex");
        assertThat(api.get("/api/v1/computed-properties").expect(200).json().at("/0/property").asString()).isEqualTo("bmi");
    }
}
