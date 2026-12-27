package com.nexoai.ontology.object;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** Objects only go through the states of their type. */
class LifecycleIT extends IntegrationTest {

    private static final Map<String, Object> LIFECYCLE = Map.of("property", "status", "initial", "draft", "transitions", List.of(
            Map.of("from", "draft", "to", "submitted"), Map.of("from", "submitted", "to", "draft"), Map.of("from", "submitted", "to", "paid", "action", "pay")));

    private TestTenant tenant;
    private String type;

    @BeforeEach
    void schema() {
        tenant = newTenant();
        type = tenant.api().post("/api/v1/ontology/object-types", Map.of("apiName", "Invoice", "displayName", "Invoice", "properties", List.of(
                Map.of("apiName", "no", "displayName", "No", "dataType", "STRING", "isRequired", true),
                Map.of("apiName", "amount", "displayName", "Amount", "dataType", "DECIMAL"),
                Map.of("apiName", "status", "displayName", "Status", "dataType", "ENUM", "enumValues", List.of("draft", "submitted", "paid"))))).expect(201).json().path("id").asString();
        tenant.api().graphql("mutation { registerActionType(input: {apiName: \"pay\", displayName: \"Pay\", targetObjectType: \"Invoice\", validationRules: [{property: \"amount\", rule: \"NOT_NULL\", errorMessage: \"The amount is missing\"}]}) { id } }", Map.of()).data("registerActionType");
        tenant.api().put(path(), LIFECYCLE).expect(204);
    }

    private String path() {
        return "/api/v1/ontology/object-types/" + type + "/lifecycle";
    }

    private JsonNode invoice(Map<String, ?> properties) {
        return tenant.api().post("/api/v1/objects", Map.of("objectType", "Invoice", "properties", properties)).expect(201).json();
    }

    private JsonNode pay(String id, Map<String, ?> parameters) {
        return tenant.api().graphql("mutation($id: ID!, $p: JSON!) { executeAction(actionType: \"pay\", objectId: $id, params: $p) { status message } }", Map.of("id", id, "p", parameters)).data("executeAction");
    }

    @Test
    void an_object_goes_from_the_first_state_to_the_last() {
        JsonNode created = invoice(Map.of("no", "1"));
        String id = created.path("id").asString();
        assertThat(created.at("/properties/status").asString()).isEqualTo("draft");
        JsonNode state = tenant.api().get("/api/v1/objects/" + id + "/transitions").expect(200).json();
        assertThat(state.toString()).isEqualTo("{\"property\":\"status\",\"state\":\"draft\",\"transitions\":[{\"from\":\"draft\",\"to\":\"submitted\"}]}");

        tenant.api().post("/api/v1/objects/" + id + "/transitions", Map.of("to", "submitted", "expectedVersion", 1)).expect(200);
        assertThat(tenant.api().graphql("query($id: ID!) { getObject(id: $id) { transitions { to action } } }", Map.of("id", id)).data("getObject").toString())
                .isEqualTo("{\"transitions\":[{\"to\":\"draft\",\"action\":null},{\"to\":\"paid\",\"action\":\"pay\"}]}");
        assertThat(pay(id, Map.of("status", "paid")).path("message").asString()).isEqualTo("The amount is missing");
        assertThat(pay(id, Map.of("status", "paid", "amount", 5)).path("status").asString()).isEqualTo("EXECUTED");
        assertThat(tenant.api().get("/api/v1/audit?resourceId=" + id).expect(200).json().valueStream().filter(e -> e.path("type").asString().equals("STATE_CHANGED"))
                .map(e -> e.at("/details/from").asString() + " > " + e.at("/details/to").asString()).toList()).containsExactly("submitted > paid", "draft > submitted");
    }

    @Test
    void every_other_way_is_refused() {
        String id = invoice(Map.of("no", "1", "status", "draft")).path("id").asString();
        JsonNode refused = tenant.api().post("/api/v1/objects/" + id + "/transitions", Map.of("to", "paid")).expect(409).json();
        assertThat(refused.path("code").asString()).isEqualTo("INVALID_TRANSITION");
        assertThat(refused.at("/errors/0/to").asString()).as("what is possible").isEqualTo("submitted");
        tenant.api().patch("/api/v1/objects/" + id, Map.of("status", "paid")).expect(409);
        tenant.api().patch("/api/v1/objects/" + id, Map.of("amount", 7)).expect(200);
        tenant.api().post("/api/v1/objects", Map.of("objectType", "Invoice", "properties", Map.of("no", "2", "status", "paid"))).expect(409);
        tenant.api().post("/api/v1/objects/" + id + "/transitions", Map.of("to", "submitted")).expect(200);
        assertThat(tenant.api().post("/api/v1/objects/" + id + "/transitions", Map.of("to", "paid")).expect(409).json().path("detail").asString()).contains("Only the action pay");
        assertThat(tenant.api().graphql("mutation($id: ID!) { updateObject(objectId: $id, properties: {status: \"paid\"}) { id } }", Map.of("id", id)).json().at("/errors/0/extensions/code").asString())
                .isEqualTo("INVALID_TRANSITION");
    }

    @Test
    void of_two_people_at_the_same_time_one_wins() throws Exception {
        String id = invoice(Map.of("no", "1")).path("id").asString();
        Callable<Integer> submit = () -> tenant.api().post("/api/v1/objects/" + id + "/transitions", Map.of("to", "submitted", "expectedVersion", 1)).status();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Integer> answers = pool.invokeAll(List.of(submit, submit, submit, submit)).stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).sorted().toList();
            assertThat(answers).containsExactly(200, 409, 409, 409);
        }
    }

    @Test
    void sources_report_what_has_happened_elsewhere() {
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "erp", "connectorType", "PUSH")).expect(201);
        for (String status : List.of("paid", "draft")) {
            assertThat(tenant.api().post("/api/v1/objects/batch", Map.of("source", "erp", "items", List.of(
                    Map.of("objectType", "Invoice", "externalId", "7", "properties", Map.of("no", "7", "status", status))))).expect(200).json().path("rejected").asInt()).isZero();
        }
    }

    @Test
    void a_lifecycle_has_to_make_sense() {
        for (Map<String, ?> wrong : List.of(Map.of("property", "no", "initial", "draft", "transitions", List.of(Map.of("from", "draft", "to", "paid"))),
                Map.of("property", "status", "initial", "new", "transitions", List.of(Map.of("from", "draft", "to", "paid"))),
                Map.of("property", "status", "initial", "draft", "transitions", List.of()),
                Map.of("property", "status", "initial", "draft", "transitions", List.of(Map.of("from", "draft", "to", "lost"))),
                Map.of("property", "status", "initial", "draft", "transitions", List.of(Map.of("from", "draft", "to", "paid", "action", "nothing"))))) {
            tenant.api().put(path(), wrong).expect(422);
        }
        String status = tenant.api().get("/api/v1/ontology/object-types/" + type).expect(200).json().path("properties").valueStream()
                .filter(p -> p.path("apiName").asString().equals("status")).findFirst().orElseThrow().path("id").asString();
        tenant.api().delete("/api/v1/ontology/object-types/" + type + "/properties/" + status).expect(409);
        newUser(tenant, Role.MEMBER).put(path(), LIFECYCLE).expect(403);
        assertThat(tenant.api().get("/api/v1/ontology/schema").expect(200).json().at("/lifecycles/Invoice/initial").asString()).isEqualTo("draft");
        tenant.api().delete(path()).expect(204);
        tenant.api().get(path()).expect(204);
        String id = invoice(Map.of("no", "1", "status", "paid")).path("id").asString();
        tenant.api().patch("/api/v1/objects/" + id, Map.of("status", "draft")).expect(200);
    }
}
