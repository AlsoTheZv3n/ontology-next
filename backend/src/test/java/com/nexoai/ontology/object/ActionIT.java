package com.nexoai.ontology.object;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ActionIT extends IntegrationTest {

    private static final String DECIDE = "mutation($id: ID!, $ok: Boolean!) { decideAction(id: $id, approved: $ok) { status message objectId } }";

    private TestTenant tenant;
    private Workspace w;
    private Api member, admin;
    private String order;

    @BeforeEach
    void orders() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        member = newUser(tenant, Role.MEMBER);
        admin = newUser(tenant, Role.ADMIN);
        w.type("Order", "no:STRING*", "status:STRING", "amount:DECIMAL");
        w.type("Invoice", "no:STRING");
        order = w.object("Order", Map.of("no", "1", "status", "open"));
    }

    private void register(String input) {
        w.api().graphql("mutation { registerActionType(input: {displayName: \"x\", targetObjectType: \"Order\", " + input + "}) { id } }", Map.of())
                .data("registerActionType");
    }

    private JsonNode execute(Api api, String action, String objectId, Map<String, ?> params) {
        Map<String, Object> variables = new java.util.HashMap<>(Map.of("a", action, "p", params));
        if (objectId != null) variables.put("id", objectId);
        return api.graphql("mutation($a: String!, $id: ID, $p: JSON!) { executeAction(actionType: $a, objectId: $id, params: $p) { success status objectId message auditLogId } }",
                variables).data("executeAction");
    }

    @Test
    void an_approved_action_is_executed_once() throws Exception {
        register("apiName: \"close\", requiresApproval: true");
        JsonNode pending = execute(member, "close", order, Map.of("status", "closed"));
        assertThat(pending.path("status").asString()).isEqualTo("PENDING_APPROVAL");
        assertThat(w.get(order).at("/properties/status").asString()).isEqualTo("open");
        String id = pending.path("auditLogId").asString();

        JsonNode queue = admin.graphql("{ getPendingActions { id beforeState afterState performedBy } }", Map.of()).data("getPendingActions");
        assertThat(queue.at("/0/beforeState/status").asString() + ">" + queue.at("/0/afterState/status").asString()).isEqualTo("open>closed");

        AtomicInteger executed = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            Thread.ofVirtual().start(() -> {
                if (admin.graphql(DECIDE, Map.of("id", id, "ok", true)).json().at("/data/decideAction/status").asString("").equals("EXECUTED")) executed.incrementAndGet();
                done.countDown();
            });
        }
        done.await();
        assertThat(executed).hasValue(1);
        assertThat(w.get(order).path("version").asInt()).isEqualTo(2);
        assertThat(w.get(order).at("/properties/status").asString()).isEqualTo("closed");
        Api.Response again = admin.graphql(DECIDE, Map.of("id", id, "ok", false));
        assertThat(again.json().at("/errors/0/extensions/code").asString()).isEqualTo("CONFLICT");
    }

    @Test
    void a_rejected_action_changes_nothing() {
        register("apiName: \"close\", requiresApproval: true");
        String id = execute(member, "close", order, Map.of("status", "closed")).path("auditLogId").asString();
        assertThat(admin.graphql(DECIDE, Map.of("id", id, "ok", false)).data("decideAction").path("status").asString()).isEqualTo("REJECTED");
        assertThat(admin.graphql(DECIDE, Map.of("id", id, "ok", true)).hasGraphQlErrors()).isTrue();
        assertThat(w.get(order).path("version").asInt()).isEqualTo(1);
    }

    @Test
    void approval_needs_the_permission_and_a_second_person() {
        register("apiName: \"close\", requiresApproval: true");
        register("apiName: \"reopen\", requiresApproval: true, allowSelfApproval: true");
        String byMember = execute(member, "close", order, Map.of("status", "closed")).path("auditLogId").asString();
        assertThat(newUser(tenant, Role.MEMBER).graphql(DECIDE, Map.of("id", byMember, "ok", true)).json().at("/errors/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
        String byAdmin = execute(admin, "close", order, Map.of("status", "closed")).path("auditLogId").asString();
        assertThat(admin.graphql(DECIDE, Map.of("id", byAdmin, "ok", true)).json().at("/errors/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
        String selfApproved = execute(admin, "reopen", order, Map.of("status", "open again")).path("auditLogId").asString();
        assertThat(admin.graphql(DECIDE, Map.of("id", selfApproved, "ok", true)).data("decideAction").path("status").asString()).isEqualTo("EXECUTED");
    }

    @Test
    void what_was_not_reviewed_is_not_executed() {
        register("apiName: \"close\", requiresApproval: true");
        String id = execute(member, "close", order, Map.of("status", "closed")).path("auditLogId").asString();
        w.api().patch("/api/v1/objects/" + order, Map.of("amount", 1_000_000)).expect(200);
        JsonNode result = admin.graphql(DECIDE, Map.of("id", id, "ok", true)).data("decideAction");
        assertThat(result.path("status").asString()).isEqualTo("FAILED");
        assertThat(result.path("message").asString()).contains("changed in the meantime");
        assertThat(w.get(order).at("/properties/status").asString()).isEqualTo("open");
    }

    @Test
    void actions_apply_to_their_type_and_need_what_they_need() {
        register("apiName: \"close\", validationRules: [{property: \"amount\", rule: \"MAX:100\", errorMessage: \"too much\"}]");
        String invoice = w.object("Invoice", Map.of("no", "9"));
        for (JsonNode failed : List.of(execute(member, "close", invoice, Map.of()), execute(member, "close", null, Map.of()),
                execute(member, "close", order, Map.of("amount", 101)), execute(member, "close", order, Map.of("color", "red")))) {
            assertThat(failed.path("status").asString()).isEqualTo("FAILED");
            assertThat(failed.path("message").asString()).isNotBlank();
        }
        assertThat(execute(member, "close", order, Map.of("amount", 100)).path("success").asBoolean()).isTrue();
        assertThat(w.api().graphql("{ getActionLog { status } }", Map.of()).data("getActionLog").findValuesAsString("status"))
                .containsExactlyInAnyOrder("FAILED", "FAILED", "FAILED", "FAILED", "EXECUTED");
    }

    @Test
    void side_effects_run_after_commit_with_retries() throws Exception {
        try (StubServer server = new StubServer()) {
            server.enqueue(500, "{}");
            server.enqueue(200, "{}");
            register("apiName: \"notify\", sideEffects: [{type: \"WEBHOOK\", config: {url: \"" + server.url("/hook") + "\"}}]");
            execute(member, "notify", order, Map.of("color", "red"));   // refused, so nothing is sent
            String id = execute(member, "notify", order, Map.of("status", "sent")).path("auditLogId").asString();
            Workspace.eventually(() -> server.requests().size() == 2);
            StubServer.Request second = server.requests().get(1);
            assertThat(second.headers().get("x-nexo-delivery")).isEqualTo(id);
            assertThat(mapper.readTree(second.body()).at("/data/status").asString()).isEqualTo("sent");
            Workspace.eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type = 'SIDE_EFFECT'", Long.class, tenant.id()) == 0);
        }
    }

    @Test
    void a_side_effect_that_keeps_failing_is_set_aside_and_can_be_repeated() throws Exception {
        try (StubServer server = new StubServer()) {
            server.otherwise(503, "{}");
            register("apiName: \"notify\", sideEffects: [{type: \"WEBHOOK\", config: {url: \"" + server.url("/hook") + "\"}}]");
            execute(member, "notify", order, Map.of("status", "sent"));
            Workspace.eventually(() -> !server.requests().isEmpty());
            ownerJdbc.update("UPDATE jobs SET attempts = 7, run_at = now(), status = 'PENDING' WHERE tenant_id = ? AND type = 'SIDE_EFFECT'", tenant.id());
            Workspace.eventually(() -> admin.get("/api/v1/jobs/dead").expect(200).json().size() == 1);
            JsonNode dead = admin.get("/api/v1/jobs/dead").json().get(0);
            assertThat(dead.path("last_error").asString()).contains("503");
            server.otherwise(200, "{}");
            admin.post("/api/v1/jobs/" + dead.path("id").asString() + "/retry", null).expect(202);
            Workspace.eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type = 'SIDE_EFFECT'", Long.class, tenant.id()) == 0);
        }
    }

    @Test
    void broken_definitions_are_refused() {
        for (String input : List.of("validationRules: [{property: \"amount\", rule: \"MAX:many\", errorMessage: \"x\"}]",
                "validationRules: [{property: \"nope\", rule: \"NOT_NULL\", errorMessage: \"x\"}]", "sideEffects: [{type: \"FAX\", config: {}}]",
                "sideEffects: [{type: \"WEBHOOK\", config: {url: \"http://169.254.169.254/latest\"}}]")) {
            assertThat(w.api().graphql("mutation { registerActionType(input: {apiName: \"a\", displayName: \"x\", targetObjectType: \"Order\", " + input + "}) { id } }",
                    Map.of()).json().at("/errors/0/extensions/code").asString()).as(input).isEqualTo("VALIDATION_FAILED");
        }
    }
}
