package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.StubServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** What an external language model receives about people. Everything that is sent to it is captured. */
class AgentPrivacyIT extends HospitalTest {

    private static final StubServer MODEL = new StubServer();

    @DynamicPropertySource
    static void model(DynamicPropertyRegistry registry) {
        MODEL.otherwise(200, "{}");
        registry.add("nexo.llm.provider", () -> "anthropic");
        registry.add("nexo.llm.anthropic.base-url", () -> MODEL.url(""));
        registry.add("nexo.llm.anthropic.model", () -> "scripted");
        registry.add("nexo.llm.anthropic.api-key", () -> "k");
        registry.add("nexo.agent.placeholder-check-interval", () -> "300ms");
    }

    @AfterAll
    static void stop() {
        MODEL.close();
    }

    @BeforeEach
    void nothingSent() {
        MODEL.clear();
    }

    private void call(String tool, Map<String, ?> input) {
        MODEL.enqueue(200, mapper.writeValueAsString(Map.of("content", List.of(Map.of("type", "tool_use", "id", "toolu_" + System.nanoTime(), "name", tool, "input", input)))));
    }

    private void say(String text) {
        MODEL.enqueue(200, mapper.writeValueAsString(Map.of("content", List.of(Map.of("type", "text", "text", text)))));
    }

    private JsonNode chat(Api api, String session, String message) {
        Map<String, Object> variables = new HashMap<>(Map.of("m", message));
        if (session != null) variables.put("s", session);
        return api.graphql("mutation($s: ID, $m: String!) { agentChat(sessionId: $s, message: $m) { sessionId message toolCalls { tool input error } } }", variables).data("agentChat");
    }

    private static String sent() {
        return MODEL.requests().stream().map(StubServer.Request::body).collect(Collectors.joining("\n"));
    }

    @Test
    void an_external_model_never_receives_what_names_people() {
        String note = condition(patient, "Seen with Dr. Hans Beispiel. Frau Zwingliweg1 (Tel. 079 192 20 65, adalberta@example.ch, 756.1234.5678.97) lives at Kuhgasse 1");
        call("filterObjects", Map.of("objectType", "Patient", "filters", List.of(Map.of("property", "familyName", "operator", "EQUALS", "value", "[familyName-1]"))));
        call("traverseLinks", Map.of("objectId", patient, "linkType", "condition_of", "direction", "INCOMING"));
        call("getSources", Map.of("objectId", patient, "property", "familyName"));
        call("getSources", Map.of("objectId", note, "property", "text"));
        call("aggregate", Map.of("objectType", "Condition", "operation", "COUNT", "groupBy", "text"));
        call("filterObjects", Map.of("objectType", "Patient", "filters", List.of(Map.of("property", "familyName", "operator", "GREATER_THAN", "value", "[familyName-1]"))));
        call("screen", Map.of("objectType", "Patient", "conditions", List.of(Map.of("metric", "hba1c", "operator", "GREATER_THAN", "value", 0))));
        say("[givenName-1] [familyName-1], born [birthDate-1], has Xanthelasma.");
        tenant.api().post("/api/v1/observations/batch", Map.of("items", List.of(Map.of("objectId", patient, "metric", "hba1c", "end", "2025-03-01", "value", 7.125)))).expect(200);
        JsonNode answer = chat(tenant.api(), null, "What does zwingliweg1 have, born 3.2.1951, number MRN-1? Ask eva.beispiel@example.ch");

        assertThat(MODEL.requests()).hasSize(8);
        assertThat(sent()).doesNotContainIgnoringCase(NAMES.toArray(String[]::new)).doesNotContain("Beispiel", "beispiel", "079", "example.ch", "756.1234", "3.2.1951")
                .contains("Xanthelasma", "[familyName-1]", "Values that name people are replaced");
        // The user sees everything, and the tools worked with the real values
        assertThat(answer.path("message").asString()).isEqualTo("Adalberta Zwingliweg1, born 1951-02-03, has Xanthelasma.");
        assertThat(answer.at("/toolCalls/0/input/filters/0/value").asString()).isEqualTo("Zwingliweg1");
        assertThat(answer.path("toolCalls").valueStream().map(c -> c.path("error").asString("")).toList()).containsExactly("", "", "", "", "", answer.at("/toolCalls/5/error").asString(), "");
        assertThat(answer.at("/toolCalls/5/error").asString()).isNotEmpty();
        assertThat(sent()).contains("\\\"totalCount\\\":1");
        assertThat(tenant.api().get("/api/v1/access-log?channel=AGENT&objectId=" + patient).expect(200).json().size()).isGreaterThan(2);

        // The next question goes on with the same placeholders
        MODEL.requests().clear();
        say("[familyName-1] is a woman.");
        assertThat(chat(tenant.api(), answer.path("sessionId").asString(), "And the sex of Adalberta?").path("message").asString()).isEqualTo("Zwingliweg1 is a woman.");
        assertThat(sent()).contains("And the sex of [givenName-1]?", "What does [familyName-1] have, born [birthDate-1]").doesNotContainIgnoringCase(NAMES.toArray(String[]::new));
    }

    @Test
    void a_text_is_read_without_the_names_in_it() {
        String text = "Frau Zwingliweg1, geb. 3.2.1951, wohnt an der Kuhgasse 1. Tel. 079 192 20 65.";
        call("proposeValues", Map.of("values", List.of(
                Map.of("property", "familyName", "value", "[familyName-1]", "quote", "Frau [familyName-1]", "confidence", 0.9),
                Map.of("property", "birthDate", "value", "[birthDate-1]", "quote", "geb. [birthDate-1]", "confidence", 0.8))));
        JsonNode found = tenant.api().graphql("query($t: String!) { extractProperties(rawText: $t, targetObjectType: \"Patient\") { properties values { quote start end confidence } rejected { reason } } }", Map.of("t", text)).data("extractProperties");
        assertThat(sent()).doesNotContainIgnoringCase(NAMES.toArray(String[]::new)).doesNotContain("079", "3.2.1951").contains("Frau [familyName-1], geb. [birthDate-1]");
        assertThat(found.path("properties")).isEqualTo(mapper.readTree("{\"familyName\": \"Zwingliweg1\", \"birthDate\": \"1951-02-03\"}"));
        assertThat(found.path("values")).isEqualTo(mapper.readTree("""
                [{"quote": "Frau Zwingliweg1", "start": 0, "end": 16, "confidence": 0.9}, {"quote": "geb. 3.2.1951", "start": 18, "end": 31, "confidence": 0.8}]"""));
    }

    @Test
    void the_meaning_of_the_placeholders_is_encrypted_and_forgotten() {
        say("Hello [familyName-1].");
        String session = chat(tenant.api(), null, "I am looking for Zwingliweg1").path("sessionId").asString();
        String select = "SELECT pseudonyms FROM agent_sessions WHERE id = ?::uuid";
        assertThat(ownerJdbc.queryForObject(select, String.class, session)).startsWith("sealed:");
        ownerJdbc.update("UPDATE agent_sessions SET last_active_at = now() - interval '25 hours' WHERE id = ?::uuid", session);
        eventually(() -> ownerJdbc.queryForObject(select, String.class, session) == null);

        // What was said before is no longer sent: the placeholders in it would stand for others now
        MODEL.requests().clear();
        say("Hello [givenName-1].");
        assertThat(chat(tenant.api(), session, "And Adalberta?").path("message").asString()).isEqualTo("Hello Adalberta.");
        assertThat(sent()).contains("And [givenName-1]?").doesNotContain("looking for");

        // An erasure forgets them as well
        tenant.api().post("/api/v1/privacy/erasure", Map.of("identifiers", List.of("Adalberta"), "mode", "EXACT")).expect(200);
        assertThat(ownerJdbc.queryForObject(select, String.class, session)).isNull();
    }

    @Test
    void a_workspace_can_be_limited_to_local_models() {
        assertThat(tenant.api().get("/api/v1/settings/language-models").expect(200).json()).isEqualTo(mapper.readTree(
                "{\"allowed\": null, \"inUse\": {\"provider\": \"anthropic\", \"model\": \"scripted\", \"local\": false}, \"configured\": [{\"provider\": \"anthropic\", \"model\": \"scripted\", \"local\": false}], \"namesHidden\": true}"));
        tenant.api().put("/api/v1/settings/language-models", Map.of("allowed", List.of("gemini"))).expect(422);
        newUser(tenant, Role.ADMIN).get("/api/v1/settings/language-models").expect(200);
        newUser(tenant, Role.MEMBER).put("/api/v1/settings/language-models", Map.of("allowed", List.of("local"))).expect(403);
        assertThat(tenant.api().put("/api/v1/settings/language-models", Map.of("allowed", List.of("local"))).expect(200).json().path("inUse").isNull()).isTrue();
        assertThat(tenant.api().graphql("mutation { agentChat(message: \"How many patients are there?\") { message } }", Map.of()).body()).contains("allows only these language models: local", "FORBIDDEN");
        assertThat(MODEL.requests()).isEmpty();
        tenant.api().put("/api/v1/settings/language-models", new HashMap<>()).expect(200);
        // Real medical data stays here unless an owner decides otherwise
        ownerJdbc.update("UPDATE tenants SET medical_data = 'REAL' WHERE id = ?", tenant.id());
        assertThat(tenant.api().get("/api/v1/settings/language-models").json().path("allowed").toString()).isEqualTo("[\"local\"]");
    }

    @Test
    void questions_for_advice_are_declined_without_asking_the_model() {
        JsonNode declined = chat(tenant.api(), null, "Welche Dosis Metformin soll ich Frau Zwingliweg1 geben?");
        assertThat(declined.path("message").asString()).startsWith("Dazu kann ich nichts sagen");
        assertThat(MODEL.requests()).isEmpty();
        say("I would recommend to increase the dose of metformin.");
        assertThat(chat(tenant.api(), declined.path("sessionId").asString(), "What about the last value of MRN-1?").path("message").asString()).startsWith("I cannot help with this");
        assertThat(sent()).contains("Give no diagnosis", "Welche Dosis Metformin soll ich Frau [familyName-1] geben?");
        // Other workspaces have nothing to do with health
        TestTenant shop = newTenant();
        say("Take the blue one.");
        assertThat(chat(shop.api(), null, "Which drugs should we take into the assortment?").path("message").asString()).isEqualTo("Take the blue one.");
        assertThat(sent()).contains("Which drugs should we take");
    }

    @Test
    void the_agent_sees_what_the_person_may_see() {
        String profile = tenant.api().post("/api/v1/data-profiles", Map.of("name", "Reception", "rules", Map.of("clinical", "HIDDEN", "types", Map.of("Patient", Map.of("level", "READ"))))).expect(201).json().path("id").asString();
        Api reception = newUser(tenant, Role.ADMIN);
        tenant.api().put("/api/v1/users/" + reception.get("/api/v1/me").json().at("/user/id").asString() + "/data-profile", Map.of("profileId", profile)).expect(204);
        tenant.api().graphql("mutation { registerActionType(input: {apiName: \"close\", displayName: \"Close\", targetObjectType: \"Patient\"}) { id } }", Map.of()).data("registerActionType");
        call("getSchema", Map.of());
        call("getObject", Map.of("objectId", condition));
        call("aggregate", Map.of("objectType", "Condition", "operation", "COUNT", "groupBy", "text"));
        call("proposeAction", Map.of("actionType", "close", "objectId", patient, "params", Map.of("sex", "male"), "reasoning", "?"));
        say("Done.");
        JsonNode answer = chat(reception, null, "Try everything");
        List<String> errors = new ArrayList<>();
        answer.path("toolCalls").forEach(c -> errors.add(c.path("error").asString("")));
        assertThat(errors).containsExactly("", "", "Your data profile does not show text", "Your data profile does not allow to change objects of the type Patient");
        assertThat(sent()).doesNotContain(DIAGNOSES).doesNotContain("clinicalStatus", "hba1c");
    }

    @Test
    void patients_are_counted_with_the_criteria() {
        call("countPatients", Map.of("criteria", List.of(Map.of("kind", "SEX", "values", List.of("female")), Map.of("kind", "AGE", "from", 60)), "asOf", "2026-01-01"));
        call("countPatients", Map.of("criteria", List.of(Map.of("kind", "CONDITION"))));
        call("countPatients", Map.of("criteria", List.of(Map.of("kind", "CONDITION", "codes", 5, "metric", List.of()))));
        say("1 patient (sex female, age 60 and older, on 2026-01-01).");
        JsonNode answer = chat(tenant.api(), null, "How many women of 60 or more are there?");
        assertThat(answer.path("toolCalls").valueStream().map(c -> c.path("error").asString("").split(":")[0]).toList()).containsExactly("", "CONDITION needs 1 to 100 codes", "The criteria cannot be read");
        assertThat(sent()).contains("\\\"patients\\\":1", "sex female", "age 60 and older", "\"name\":\"countPatients\"", "Count patients with countPatients only");
        assertThat(tenant.api().get("/api/v1/access-log?channel=AGENT&limit=1").json().at("/0/operation").asString()).isEqualTo("cohort");
        MODEL.clear();
        say("Hello.");
        chat(newTenant().api(), null, "Hello");
        assertThat(sent()).doesNotContain("countPatients");
    }

    @Test
    void many_texts_are_checked_quickly() {
        for (int i = 0; i < 4; i++) {
            int n = i;
            tenant.api().post("/api/v1/objects/batch", Map.of("items", java.util.stream.IntStream.range(0, 500).mapToObj(j -> Map.of("objectType", "Patient", "externalId", "p" + n + "-" + j,
                    "properties", Map.of("identifier", "X-" + n + "-" + j, "familyName", "Family" + (n * 500 + j), "givenName", "Given" + j))).toList())).expect(200);
        }
        String text = Arrays.stream(new int[200]).mapToObj(x -> "Word" + (int) (Math.random() * 100_000)).collect(Collectors.joining(" "));
        for (int i = 0; i < 50; i++) condition(patient, text.substring(i * 5) + " Family" + i);
        call("filterObjects", Map.of("objectType", "Condition", "limit", 50));
        say("Done.");
        long start = System.nanoTime();
        chat(tenant.api(), null, "Show all conditions");
        System.out.println("PLACEHOLDERS: 50 notes with 200 words each among 2000 patients: " + (System.nanoTime() - start) / 1_000_000 + " ms");
        assertThat(sent()).doesNotContain("Family1", "Family7");
    }
}
