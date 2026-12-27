package com.nexoai.ontology.operations;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class WorkflowIT extends IntegrationTest {

    private final StubServer server = new StubServer();
    private TestTenant tenant;
    private Workspace w;
    private String customer, order;

    @BeforeEach
    void types() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        customer = w.type("Customer", "name:STRING", "revenue:DECIMAL", "tier:STRING");
        order = w.type("Order", "no:STRING");
        w.linkType("placed", customer, order, "ONE_TO_MANY");
        server.otherwise(200, "{\"score\": 7}");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private String workflow(String name, String trigger, String steps) {
        return tenant.api().post("/api/v1/workflows", "{\"name\": \"" + name + "\", \"trigger\": " + trigger + ", \"steps\": " + steps + "}")
                .expect(201).json().path("id").asString();
    }

    private JsonNode runs(String workflow) {
        return tenant.api().get("/api/v1/workflows/" + workflow + "/runs").expect(200).json();
    }

    /** Waits until the workflow has this many runs and all of them are finished. */
    private JsonNode finished(String workflow, int count) {
        eventually(() -> runs(workflow).size() == count && runs(workflow).valueStream()
                .allMatch(r -> List.of("COMPLETED", "FAILED", "CANCELLED").contains(r.path("status").asString())));
        return runs(workflow);
    }

    private JsonNode run(String workflow, Object data) {
        Api.Response started = tenant.api().post("/api/v1/workflows/" + workflow + "/trigger", data).expect(202);
        String path = "/api/v1/workflows/runs/" + started.json().path("id").asString();
        eventually(() -> List.of("COMPLETED", "FAILED").contains(tenant.api().get(path).json().path("status").asString()));
        return tenant.api().get(path).json();
    }

    private static List<String> names(JsonNode run) {
        return run.path("results").valueStream().map(r -> r.path("step").asString()).toList();
    }

    @Test
    void steps_pass_values_on_and_conditions_choose() {
        String id = workflow("score", "null", """
                [{"name": "call", "type": "WEBHOOK", "url": "%s", "headers": {"X-Key": "HOOK-SECRET"}, "body": {"customer": "${trigger.name}", "amount": "${trigger.amount}"}},
                 {"name": "total", "type": "COMPUTE", "expression": "steps.call.body.score * 2 + trigger.amount"},
                 {"name": "large", "type": "CONDITION", "expression": "last > 20", "then": [{"name": "yes", "type": "LOG", "message": "large: ${steps.total}"}],
                  "else": [{"name": "no", "type": "LOG", "message": "small: ${steps.total}"}]},
                 {"name": "pause", "type": "WAIT", "seconds": 1}, {"name": "end", "type": "LOG", "message": "done"}]""".formatted(server.url("/hook")));
        JsonNode large = run(id, Map.of("name", "Alpha", "amount", 10.5));
        assertThat(names(large)).containsExactly("call", "total", "large", "yes", "pause", "end");
        assertThat(large.at("/results/3/output/message").asString()).isEqualTo("large: 24.5");
        assertThat(mapper.readTree(server.requests().getFirst().body())).isEqualTo(mapper.readTree("{\"customer\": \"Alpha\", \"amount\": 10.5}"));
        assertThat(server.requests().getFirst().headers()).containsEntry("x-key", "HOOK-SECRET").containsKey("idempotency-key");
        assertThat(names(run(id, Map.of("name", "B", "amount", 1)))).contains("no").doesNotContain("yes");

        // Secrets do not come back, and an update keeps them unless the address changes
        JsonNode definition = tenant.api().get("/api/v1/workflows/" + id).json();
        assertThat(definition.toString()).doesNotContain("HOOK-SECRET").contains("********");
        assertThat(ownerJdbc.queryForObject("SELECT steps::text FROM workflows WHERE id = ?::uuid", String.class, id)).doesNotContain("HOOK-SECRET");
        String body = definition.toString().replace("\"done\"", "\"ready\"");
        tenant.api().put("/api/v1/workflows/" + id, body).expect(200);
        run(id, Map.of("name", "C", "amount", 1));
        assertThat(server.requests().getLast().headers()).containsEntry("x-key", "HOOK-SECRET");
        assertThat(tenant.api().put("/api/v1/workflows/" + id, body.replace("localhost", "example.com")).expect(422).body()).contains("Enter the headers again");
    }

    @Test
    void every_kind_of_trigger() {
        String created = workflow("created", "{\"type\": \"OBJECT_CREATED\", \"objectType\": \"Customer\", \"condition\": \"object.properties.revenue > 100\"}",
                "[{\"type\": \"LOG\", \"message\": \"${trigger.object.properties.name}\"}]");
        String updated = workflow("updated", "{\"type\": \"OBJECT_UPDATED\", \"objectType\": \"Customer\", \"properties\": [\"revenue\"]}",
                "[{\"type\": \"LOG\", \"message\": \"${trigger.before.revenue} -> ${trigger.object.properties.revenue}\"}]");
        String deleted = workflow("deleted", "{\"type\": \"OBJECT_DELETED\", \"objectType\": \"Customer\"}", "[{\"type\": \"LOG\", \"message\": \"${trigger.id}\"}]");
        String linked = workflow("linked", "{\"type\": \"LINK_CREATED\", \"linkType\": \"placed\"}", "[{\"type\": \"LOG\", \"message\": \"${trigger.link.targetId}\"}]");
        String unlinked = workflow("unlinked", "{\"type\": \"LINK_DELETED\", \"linkType\": \"placed\"}", "[{\"type\": \"LOG\", \"message\": \"gone\"}]");

        w.object("Customer", Map.of("name", "small", "revenue", 5));
        String big = w.object("Customer", Map.of("name", "big", "revenue", 500));
        assertThat(finished(created, 1).at("/0/results/0/output/message").asString()).isEqualTo("big");
        tenant.api().patch("/api/v1/objects/" + big, Map.of("name", "renamed")).expect(200);
        tenant.api().patch("/api/v1/objects/" + big, Map.of("revenue", 600)).expect(200);
        assertThat(finished(updated, 1).at("/0/results/0/output/message").asString()).isEqualTo("500 -> 600");
        String o = w.object("Order", Map.of("no", "1"));
        w.link("placed", big, o);
        assertThat(finished(linked, 1).at("/0/results/0/output/message").asString()).isEqualTo(o);
        tenant.api().delete("/api/v1/objects/" + big).expect(204);
        assertThat(finished(deleted, 1).at("/0/results/0/output/message").asString()).isEqualTo(big);
        finished(unlinked, 1);
        assertThat(finished(created, 1).at("/0/createdBy").asString()).isEqualTo(tenant.email());
    }

    @Test
    void a_schedule_starts_runs_once() {
        String id = workflow("nightly", "{\"type\": \"SCHEDULE\", \"cron\": \"0 0 3 * * *\"}", "[{\"type\": \"LOG\", \"message\": \"${trigger.time}\"}]");
        assertThat(runs(id).size()).isZero();
        ownerJdbc.update("UPDATE workflows SET next_run_at = now() - interval '3 days' WHERE id = ?::uuid", id);
        finished(id, 1);
        JsonNode next = tenant.api().get("/api/v1/workflows/" + id).json().path("nextRunAt");
        assertThat(java.time.Instant.parse(next.asString())).isAfter(java.time.Instant.now());
        assertThat(finished(id, 1).size()).isEqualTo(1);
    }

    @Test
    void failed_steps_are_repeated_and_then_reported() {
        Api admin = newUser(tenant, Role.ADMIN);
        server.enqueue(500, "{}");
        server.enqueue(503, "{}");
        String id = workflow("retry", "null", "[{\"name\": \"call\", \"type\": \"WEBHOOK\", \"url\": \"" + server.url("/x") + "\", \"retry\": {\"attempts\": 3, \"backoffSeconds\": 1}}]");
        JsonNode run = run(id, null);
        assertThat(run.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(run.at("/results/0/attempts").asInt()).isEqualTo(3);
        assertThat(server.requests().stream().map(r -> r.headers().get("idempotency-key")).distinct()).hasSize(1);

        server.otherwise(500, "{\"why\": \"broken\"}");
        String failing = workflow("fails", "null", """
                [{"name": "ignored", "type": "WEBHOOK", "url": "%1$s", "continueOnError": true}, {"name": "call", "type": "WEBHOOK", "url": "%1$s"}, {"name": "never", "type": "LOG", "message": "x"}]
                """.formatted(server.url("/x")));
        JsonNode failed = run(failing, null);
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        assertThat(failed.path("error").asString()).isEqualTo("call: HTTP 500");
        assertThat(names(failed)).containsExactly("ignored", "call");
        assertThat(failed.at("/results/0/output/body/why").asString()).isEqualTo("broken");
        run(failing, null);
        eventually(() -> admin.get("/api/v1/notifications?unreadOnly=true").json().valueStream().filter(n -> n.path("type").asString().equals("WORKFLOW_FAILED")).count() == 1);
    }

    @Test
    void a_step_that_hangs_is_left_behind_and_a_waiting_run_can_be_cancelled() {
        server.answer(r -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new StubServer.Answer(200, "{}", Map.of());
        });
        JsonNode hanging = run(workflow("hangs", "null", "[{\"name\": \"call\", \"type\": \"WEBHOOK\", \"url\": \"" + server.url("/x") + "\", \"timeoutSeconds\": 1}]"), null);
        assertThat(hanging.path("status").asString()).isEqualTo("FAILED");

        String id = workflow("waits", "null", "[{\"type\": \"WAIT\", \"seconds\": 3600}, {\"type\": \"LOG\", \"message\": \"x\"}]");
        String run = tenant.api().post("/api/v1/workflows/" + id + "/trigger", null).expect(202).json().path("id").asString();
        eventually(() -> tenant.api().get("/api/v1/workflows/runs/" + run).json().path("status").asString().equals("WAITING"));
        assertThat(tenant.api().post("/api/v1/workflows/runs/" + run + "/cancel", null).expect(200).json().path("status").asString()).isEqualTo("CANCELLED");
        tenant.api().post("/api/v1/workflows/runs/" + run + "/cancel", null).expect(409);
    }

    @Test
    void a_workflow_that_starts_itself_comes_to_an_end() {
        tenant.api().graphql("""
                mutation { registerActionType(input: {apiName: "raise", displayName: "Raise", targetObjectType: "Customer", operation: UPDATE}) { apiName } }
                """, Map.of()).data("registerActionType");
        String id = workflow("loop", "{\"type\": \"OBJECT_UPDATED\", \"objectType\": \"Customer\"}", """
                [{"type": "EXECUTE_ACTION", "actionType": "raise", "params": {"revenue": "${trigger.object.properties.revenue + 1}"}}]""");
        String object = w.object("Customer", Map.of("name", "a", "revenue", 0));
        tenant.api().patch("/api/v1/objects/" + object, Map.of("revenue", 1)).expect(200);
        JsonNode runs = finished(id, 7);
        assertThat(runs.at("/0/error").asString()).contains("6 times in a row");
        assertThat(w.get(object).at("/properties/revenue").asInt()).isEqualTo(7);
        assertThat(w.get(object).at("/properties/name").asString()).isEqualTo("a");
    }

    @Test
    void mistakes_are_found_when_saving() {
        for (String steps : List.of("[]", "[{\"type\": \"NOPE\"}]", "[{\"type\": \"LOG\"}]", "[{\"type\": \"LOG\", \"message\": \"${1 +}\"}]", "[{\"type\": \"CONDITION\", \"expression\": \"a =\"}]",
                "[{\"type\": \"WAIT\", \"seconds\": -1}]", "[{\"type\": \"LOG\", \"name\": \"a\", \"message\": \"1\"}, {\"type\": \"LOG\", \"name\": \"a\", \"message\": \"2\"}]",
                "[{\"type\": \"LOG\", \"message\": \"1\", \"retry\": {\"attempts\": 99}}]", "[{\"type\": \"WEBHOOK\"}]", "[{\"type\": \"NOTIFY\", \"title\": \"x\"}]", "[1]")) {
            tenant.api().post("/api/v1/workflows", "{\"name\": \"x\", \"steps\": " + steps + "}").expect(422);
        }
        for (String trigger : List.of("{\"type\": \"OBJECT_CREATED\"}", "{\"type\": \"SCHEDULE\", \"cron\": \"* * * * * *\"}", "{\"type\": \"SCHEDULE\"}", "{}",
                "{\"type\": \"OBJECT_UPDATED\", \"objectType\": \"Customer\", \"properties\": [\"nope\"]}", "{\"type\": \"OBJECT_CREATED\", \"objectType\": \"Customer\", \"condition\": \"(\"}")) {
            tenant.api().post("/api/v1/workflows", "{\"name\": \"x\", \"trigger\": " + trigger + ", \"steps\": [{\"type\": \"LOG\", \"message\": \"x\"}]}").expect(422);
        }
        newUser(tenant, Role.MEMBER).post("/api/v1/workflows", Map.of("name", "x", "steps", List.of())).expect(403);
    }
}
