package com.nexoai.ontology.agent;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Values out of texts, with a scripted local model that speaks the protocol of Ollama. */
class ExtractionIT extends IntegrationTest {

    private static final StubServer MODEL = new StubServer();
    private static final String TEXT = "Die Alder AG aus Bern (gegründet am 12. Mai 1998) erzielte 2025 einen Umsatz von 1,2 Mio. CHF und beschäftigt zwölf Personen. Status: aktiv.";

    private static final Comparator<JsonNode> SAME_VALUE = (a, b) -> a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1;

    @DynamicPropertySource
    static void model(DynamicPropertyRegistry registry) {
        MODEL.answer(r -> new StubServer.Answer(200, r.path().equals("/api/tags") ? "{\"models\": [{\"name\": \"small\"}]}" : "{}", Map.of()));
        registry.add("nexo.llm.provider", () -> "ollama");
        registry.add("nexo.llm.ollama.base-url", () -> MODEL.url(""));
        registry.add("nexo.llm.ollama.model", () -> "small");
    }

    @AfterAll
    static void stop() {
        MODEL.close();
    }

    private TestTenant tenant;
    private Api member;
    private String type;

    @BeforeEach
    void companies() {
        MODEL.clear();
        tenant = newTenant();
        member = newUser(tenant, Role.MEMBER);
        type = new Workspace(tenant.api()).type("Company", "name:STRING*", "city:STRING", "founded:DATE", "revenue:DECIMAL", "employees:INTEGER", "active:BOOLEAN",
                "vat:STRING*", "floor:QUANTITY", "tags:ARRAY", "place:GEO_POINT");
    }

    private void answer(Object message) {
        MODEL.enqueue(200, mapper.writeValueAsString(Map.of("message", message, "prompt_eval_count", 100, "eval_count", 20)));
    }

    private void propose(Object... values) {
        answer(Map.of("content", "", "tool_calls", List.of(Map.of("function", Map.of("name", "proposeValues", "arguments", Map.of("values", List.of(values)))))));
    }

    private static Map<String, Object> value(String property, Object value, String quote, double confidence) {
        return Map.of("property", property, "value", value, "quote", quote, "confidence", confidence);
    }

    private Api.Response extract(Api api, String text) {
        return api.graphql("query($t: String!) { extractProperties(rawText: $t, targetObjectType: \"Company\") { objectType properties missing rejected { property value reason } "
                + "values { property value confidence start end quote } model inputTokens outputTokens cost } }", Map.of("t", text));
    }

    @Test
    void values_come_with_their_passage_and_fit_the_type() {
        propose(value("name", "Alder AG", "Alder AG", 0.98), value("city", "Bern", "aus Bern", 0.9), value("founded", "1998-05-12", "12. Mai 1998", 0.95),
                value("revenue", "1200000", "1,2 Mio. CHF", 0.9), value("employees", 12, "zwölf Personen", 0.9), value("active", "true", "Status: aktiv", 0.8));
        JsonNode found = extract(member, TEXT).data("extractProperties");

        assertThat(found.path("properties")).isEqualTo(mapper.readTree("""
                {"name": "Alder AG", "city": "Bern", "founded": "1998-05-12", "revenue": 1200000, "employees": 12, "active": true}"""));
        for (JsonNode v : found.path("values")) assertThat(TEXT.substring(v.path("start").asInt(), v.path("end").asInt())).isEqualTo(v.path("quote").asString()).isNotEmpty();
        assertThat(found.at("/values/4/confidence").asDouble()).as("the passage has no 12 in it").isEqualTo(0.5);
        assertThat(found.at("/values/3/confidence").asDouble()).isEqualTo(0.9);
        assertThat(found.path("missing")).isEqualTo(mapper.readTree("[\"vat\"]"));
        assertThat(found.path("rejected")).isEmpty();
        assertThat(found.path("inputTokens").asInt()).isEqualTo(100);
        assertThat(found.path("model").asString()).isEqualTo("small");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM ontology_objects WHERE tenant_id = ?", Integer.class, tenant.id())).as("only a proposal").isZero();
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM usage_events WHERE tenant_id = ? AND event_type = 'AGENT_CALL'", Integer.class, tenant.id())).isEqualTo(1);

        String sent = MODEL.requests().getLast().body();
        assertThat(sent).contains("Alder AG aus Bern", "proposeValues", "employees").doesNotContain("place");
    }

    @Test
    void what_does_not_fit_or_is_not_in_the_text_is_refused() {
        propose(value("employees", "about 20", "zwölf Personen", 0.9), value("city", "Zürich", "aus Zürich", 0.9), value("size", "1", "Bern", 1), value("name", " ", "Alder AG", 1),
                value("revenue", "1.0", "1,2 Mio. CHF", 0.2), value("revenue", "1200000", "1,2 Mio. CHF", 7), value("place", "1,2", "Bern", 1));
        JsonNode found = extract(member, TEXT).data("extractProperties");
        assertThat(found.path("properties")).isEqualTo(mapper.readTree("{\"revenue\": 1200000}"));
        assertThat(found.at("/values/0/confidence").asDouble()).isEqualTo(1);
        assertThat(found.path("missing")).isEqualTo(mapper.readTree("[\"name\", \"vat\"]"));
        assertThat(found.path("rejected").valueStream().map(r -> r.path("property").asString() + ": " + r.path("reason").asString())).containsExactly(
                "employees: employees has to be a number", "city: The passage that is said to state it is not in the text", "size: There is no such property", "place: There is no such property");
    }

    @Test
    void small_models_answer_in_their_own_ways() {
        String list = mapper.writeValueAsString(List.of(value("floor", "120.5 m2", "120.5 m2", 0.9), value("tags", "[\"steel\", \"wood\"]", "steel and wood", 0.7)));
        List<Object> answers = List.of(
                Map.of("content", "Here it is:\n```json\n{\"values\": " + list + "}\n```"),
                Map.of("content", "{\"name\": \"proposeValues\", \"arguments\": {\"values\": " + list + "}}"),
                Map.of("content", "", "tool_calls", List.of(Map.of("function", Map.of("name", "proposeValues", "arguments", Map.of("values", list))))));
        for (Object answer : answers) {
            answer(answer);
            assertThat(extract(member, "They sell steel and wood on 120.5 m2.").data("extractProperties").path("properties"))
                    .isEqualTo(mapper.readTree("{\"floor\": {\"value\": 120.5, \"unit\": \"m2\"}, \"tags\": [\"steel\", \"wood\"]}"));
        }
        for (String useless : List.of("I cannot do that.", "{values: }", "{\"values\": 3}")) {
            answer(Map.of("content", useless));
            assertThat(extract(member, "x").body()).as(useless).contains("did not answer with values");
        }
        answer(Map.of("content", "{\"values\": []}"));
        assertThat(extract(member, "Nothing about companies.").data("extractProperties").path("values")).isEmpty();
    }

    /** The evaluation needs a real model. This makes sure that a perfect one would get every point. */
    @Test
    void what_the_evaluation_expects_fits_its_object_types() throws Exception {
        JsonNode evaluation = mapper.readTree(Files.readString(Path.of("../eval/extraction/texts.json")));
        Api owner = newTenant().api();
        for (JsonNode type : evaluation.path("objectTypes")) owner.post("/api/v1/ontology/object-types", type).expect(201);
        for (JsonNode text : evaluation.path("texts")) {
            propose(text.path("expected").properties().stream().map(e -> {
                JsonNode value = e.getValue().path("value");
                return value(e.getKey(), value.isObject() ? value.path("value").asString() + " " + value.path("unit").asString() : value.asString(), e.getValue().path("quote").asString(), 1);
            }).toArray());
            JsonNode found = owner.graphql("query($t: String!, $o: String!) { extractProperties(rawText: $t, targetObjectType: $o) { properties rejected { property reason } } }",
                    Map.of("t", text.path("text").asString(), "o", text.path("objectType").asString())).data("extractProperties");
            ObjectNode expected = mapper.createObjectNode();
            text.path("expected").properties().forEach(e -> expected.set(e.getKey(), e.getValue().path("value")));
            assertThat(found.path("rejected")).as(text.path("text").asString()).isEmpty();
            assertThat(found.path("properties").equals(SAME_VALUE, expected)).as(found + " for " + text).isTrue();
        }
    }

    @Test
    void who_may_not_use_the_agent_cannot_use_this() {
        assertThat(extract(newUser(tenant, Role.VIEWER), TEXT).body()).contains("FORBIDDEN");
        assertThat(extract(member, " ").body()).contains("1 to 20000 characters");
        assertThat(extract(member, "x".repeat(20_001)).body()).contains("1 to 20000 characters");
        assertThat(extract(newTenant().api(), TEXT).body()).contains("NOT_FOUND");
        assertThat(MODEL.requests()).isEmpty();
    }
}
