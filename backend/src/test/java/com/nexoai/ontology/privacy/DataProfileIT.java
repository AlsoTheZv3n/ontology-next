package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.transfer.Transfer;
import com.nexoai.ontology.config.websocket.WebSocketPublisher;
import com.nexoai.ontology.support.Api;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.zip.ZipInputStream;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** What a data profile hides is hidden on every way, for every role. */
class DataProfileIT extends HospitalTest {

    private static final Map<String, Object> RECEPTION = Map.of("clinical", "HIDDEN");
    private static final Map<String, Object> RESEARCH = Map.of("identifying", "PSEUDONYM", "otherTypes", "READ", "purpose", "Study 7", "export", true);

    @Autowired
    WebSocketPublisher publisher;

    private String profile(String name, Map<String, ?> rules) {
        return tenant.api().post("/api/v1/data-profiles", Map.of("name", name, "rules", rules)).expect(201).json().path("id").asString();
    }

    /** Somebody with this role and this profile. */
    private Api user(Role role, String profile) {
        Api user = newUser(tenant, role);
        tenant.api().put("/api/v1/users/" + user.get("/api/v1/me").expect(200).json().at("/user/id").asString() + "/data-profile", Map.of("profileId", profile)).expect(204);
        return user;
    }

    private Map<String, Object> ward() {
        return Map.of("emergency", true, "types", Map.of("Patient", Map.of("rows", Map.of("path", List.of("managed_by"), "objects", List.of(north))),
                "Condition", Map.of("rows", Map.of("path", List.of("condition_of", "managed_by"), "objects", List.of(north)))));
    }

    @Test
    void hidden_values_are_missing_in_every_answer_for_every_role() {
        String reception = profile("Reception", RECEPTION), research = profile("Research", RESEARCH);
        Map<String, Function<Api, Api.Response>> reads = reads();
        for (Role role : Role.values()) {
            Api receptionist = user(role, reception), researcher = user(role, research), unrestricted = newUser(tenant, role);
            Map<String, String> leaks = new TreeMap<>();
            int[] shown = {0, 0};
            reads.forEach((name, call) -> {
                String open = call.apply(unrestricted).body(), noDiagnosis = call.apply(receptionist).body(), noName = call.apply(researcher).body();
                if (NAMES.stream().anyMatch(open::contains)) shown[0]++;
                if (DIAGNOSES.stream().anyMatch(open::contains)) shown[1]++;
                DIAGNOSES.stream().filter(noDiagnosis::contains).forEach(d -> leaks.put(role + " " + name, d));
                NAMES.stream().filter(noName::contains).forEach(n -> leaks.put(role + " " + name, n));
            });
            assertThat(leaks).isEmpty();
            assertThat(shown[0]).as("the calls do show names to others").isGreaterThan(8);
            assertThat(shown[1]).as("the calls do show diagnoses to others").isGreaterThan(12);
        }
    }

    @Test
    void what_is_hidden_can_neither_be_asked_for_nor_changed() {
        Api reception = user(Role.ADMIN, profile("Reception", RECEPTION)), research = user(Role.ADMIN, profile("Research", RESEARCH));
        JsonNode shown = reception.get("/api/v1/objects/" + condition).expect(200).json();
        assertThat(shown.path("properties").size()).isZero();
        assertThat(shown.path("masked").valueStream().map(JsonNode::asString)).containsExactlyInAnyOrder("text", "clinicalStatus");
        for (String query : List.of("searchObjects(objectType: \"Condition\", filter: {property: \"text\", operator: EQUALS, value: \"x\"}) { totalCount }", "searchObjects(objectType: \"Condition\", sort: {property: \"text\"}) { totalCount }",
                "aggregateObjects(objectType: \"Condition\", operation: COUNT, groupBy: \"clinicalStatus\") { count }", "semanticSearch(query: \"x\", objectType: \"Condition\") { similarity }")) {
            assertThat(reception.graphql("{ " + query + " }", Map.of()).body()).as(query).contains("Your data profile does not show");
        }
        assertThat(reception.get("/api/v1/objects/" + patient + "/observations?metric=hba1c").expect(403).body()).contains("hba1c");
        reception.patch("/api/v1/objects/" + condition, Map.of("text", "changed")).expect(403);
        reception.patch("/api/v1/objects/" + patient, Map.of("street", "Seeweg 1")).expect(200);
        assertThat(research.graphql("{ searchObjects(objectType: \"Patient\", filter: {property: \"identifier\", operator: EQUALS, value: \"MRN-1\"}) { totalCount } }", Map.of()).body()).contains("does not show identifier");
    }

    @Test
    void a_pseudonym_stays_the_same_within_a_profile_only() {
        String second = profile("Study 8", RESEARCH);
        Api research = user(Role.VIEWER, profile("Study 7", RESEARCH)), colleague = user(Role.VIEWER, second);
        String path = "/api/v1/objects/" + patient;
        String pseudonym = research.get(path).expect(200).json().at("/properties/identifier").asString();
        assertThat(pseudonym).matches("P-[0-9A-F]{10}");
        assertThat(research.get(path).json().at("/properties/identifier").asString()).isEqualTo(pseudonym);
        assertThat(colleague.get(path).json().at("/properties/identifier").asString()).isNotEqualTo(pseudonym);
        assertThat(research.get(path).json().path("properties").propertyNames()).containsExactlyInAnyOrder("identifier", "birthYear", "sex");
        tenant.api().post("/api/v1/privacy/keys", null).expect(202);
        assertThat(research.get(path).json().at("/properties/identifier").asString()).as("after a new key").isEqualTo(pseudonym);
        assertThat(tenant.api().get("/api/v1/access-log?channel=UI&limit=1").json().at("/0/purpose").asString()).isEqualTo("Study 7");
    }

    @Test
    void a_profile_for_reading_writes_nowhere() {
        Api reader = user(Role.OWNER, profile("Reader", Map.of("otherTypes", "READ")));
        tenant.api().graphql("mutation { registerActionType(input: {apiName: \"close\", displayName: \"Close\", targetObjectType: \"Patient\"}) { id } }", Map.of()).data("registerActionType");
        String link = ownerJdbc.queryForObject("SELECT id::text FROM object_links WHERE tenant_id = ? LIMIT 1", String.class, tenant.id());
        long before = changes();
        Map<String, Object> values = Map.of("sex", "male");
        reader.post("/api/v1/objects", Map.of("objectType", "Patient", "properties", values)).expect(403);
        reader.put("/api/v1/objects?objectType=Patient&externalId=1", values).expect(403);
        reader.patch("/api/v1/objects/" + patient, values).expect(403);
        reader.delete("/api/v1/objects/" + patient).expect(403);
        reader.post("/api/v1/links", Map.of("linkType", "managed_by", "sourceId", patient, "targetId", south)).expect(403);
        reader.patch("/api/v1/links/" + link, Map.of()).expect(403);
        reader.delete("/api/v1/links/" + link).expect(403);
        reader.post("/api/v1/objects/batch", Map.of("items", List.of(Map.of("objectType", "Patient", "externalId", "1", "properties", values)))).expect(403);
        reader.post("/api/v1/observations/batch", Map.of("items", List.of(Map.of("objectId", patient, "metric", "hba1c", "end", "2025-01-01", "value", 1)))).expect(403);
        reader.post("/api/v1/inbound/n8n/objects/Patient", values).expect(403);
        reader.post("/api/v1/inbound/n8n/bulk/Patient", List.of(Map.of("externalId", "1", "sex", "male"))).expect(403);
        reader.post("/api/v1/inbound/n8n/callback/" + patient, values).expect(403);
        for (String mutation : List.of("createObject(objectType: \"Patient\", properties: {sex: \"male\"}) { id }", "updateObject(objectId: \"" + patient + "\", properties: {sex: \"male\"}) { id }",
                "deleteObject(objectId: \"" + patient + "\")", "createLink(linkType: \"managed_by\", sourceId: \"" + patient + "\", targetId: \"" + south + "\") { id }",
                "deleteLink(linkType: \"managed_by\", sourceId: \"" + patient + "\", targetId: \"" + north + "\")", "executeAction(actionType: \"close\", objectId: \"" + patient + "\", params: {sex: \"male\"}) { status }")) {
            assertThat(reader.graphql("mutation { " + mutation + " }", Map.of()).body()).as(mutation).contains("does not allow to change");
        }
        assertThat(changes()).isEqualTo(before);
    }

    private long changes() {
        return ownerJdbc.queryForObject("SELECT (SELECT count(*) FROM object_history WHERE tenant_id = ?) + (SELECT count(*) FROM object_links WHERE tenant_id = ?) + (SELECT count(*) FROM observations WHERE tenant_id = ?)",
                Long.class, tenant.id(), tenant.id(), tenant.id());
    }

    @Test
    void objects_of_others_do_not_exist_until_there_is_an_emergency() {
        String stranger = patient(2, south), diagnosis = condition(stranger, "Xanthelasma australis");
        Api nurse = user(Role.MEMBER, profile("Ward north", ward()));
        nurse.get("/api/v1/objects/" + patient).expect(200);
        nurse.get("/api/v1/objects/" + condition).expect(200);
        for (String hidden : List.of(stranger, diagnosis)) {
            nurse.get("/api/v1/objects/" + hidden).expect(404);
            nurse.get("/api/v1/lineage/" + hidden).expect(404);
            nurse.patch("/api/v1/objects/" + hidden, Map.of()).expect(404);
            assertThat(nurse.graphql("{ getObjectHistory(objectId: \"" + hidden + "\") { version } }", Map.of()).body()).contains("NOT_FOUND");
        }
        assertThat(count(nurse, "Patient")).isEqualTo(1);
        assertThat(count(nurse, "Condition")).isEqualTo(1);
        assertThat(nurse.graphql("{ aggregateObjects(objectType: \"Patient\", operation: COUNT) { value } }", Map.of()).data("aggregateObjects").at("/0/value").asInt()).isEqualTo(1);
        assertThat(nurse.graphql("{ loadObjectGraph(rootObjectId: \"" + south + "\", depth: 3) { nodes { objectType } } }", Map.of()).data("loadObjectGraph").path("nodes").size()).isEqualTo(1);
        assertThat(nurse.graphql("{ findPath(fromObjectId: \"" + south + "\", toObjectId: \"" + stranger + "\") { id } }", Map.of()).body()).contains("NOT_FOUND");
        nurse.post("/api/v1/objects/batch", Map.of("items", List.of(Map.of("objectType", "Patient", "externalId", "1", "properties", Map.of("sex", "male"))))).expect(403);

        nurse.post("/api/v1/me/emergency-access", Map.of("reason", "x")).expect(422);
        nurse.post("/api/v1/me/emergency-access", Map.of("reason", "Unconscious patient from the south wing", "minutes", 300)).expect(422);
        nurse.post("/api/v1/me/emergency-access", Map.of("reason", "Unconscious patient from the south wing", "minutes", 30)).expect(201);
        nurse.get("/api/v1/objects/" + stranger).expect(200);
        assertThat(nurse.get("/api/v1/me/data-profile").json().path("emergencyUntil").isString()).isTrue();
        List<JsonNode> log = tenant.api().get("/api/v1/access-log?limit=20").expect(200).json().valueStream().toList();
        assertThat(log.get(1).path("operation").asString()).isEqualTo("emergency access");
        assertThat(log.getFirst().path("objectIds").get(0).asString()).isEqualTo(stranger);
        assertThat(log.getFirst().path("purpose").asString()).isEqualTo("Emergency: Unconscious patient from the south wing");
        eventually(() -> tenant.api().get("/api/v1/notifications").expect(200).body().contains("Unconscious patient from the south wing"));
        assertThat(tenant.api().get("/api/v1/access-log/emergencies").json().size()).isEqualTo(1);

        nurse.delete("/api/v1/me/emergency-access").expect(204);
        nurse.get("/api/v1/objects/" + stranger).expect(404);
        user(Role.MEMBER, profile("Reception", RECEPTION)).post("/api/v1/me/emergency-access", Map.of("reason", "I am curious about this")).expect(403);
    }

    private static int count(Api api, String type) {
        JsonNode page = api.graphql("{ searchObjects(objectType: \"" + type + "\") { items { id } totalCount } }", Map.of()).data("searchObjects");
        assertThat(page.path("items").size()).isEqualTo(page.path("totalCount").asInt());
        return page.path("totalCount").asInt();
    }

    @Test
    void an_export_contains_what_the_person_may_see() throws Exception {
        patient(2, south);
        reads();   // comments, actions, values
        String text = export(user(Role.ADMIN, profile("Research", RESEARCH)));
        assertThat(text).contains("Xanthelasma", "7.125", "P-", "\"birthYear\"").doesNotContain(NAMES.stream().filter(n -> !n.equals("Adalberta")).toArray(String[]::new)).doesNotContain("Adalberta");
        Map<String, Object> exportingWard = new HashMap<>(ward());
        exportingWard.put("export", true);
        String north = export(user(Role.ADMIN, profile("Ward", exportingWard)));
        assertThat(north).contains("MRN-1").doesNotContain("Zwingliweg2");
        user(Role.ADMIN, profile("Reception", RECEPTION)).post("/api/v1/data/exports", Map.of()).expect(403);
        assertThat(export(tenant.api())).contains("Zwingliweg2", "Xanthelasma");
    }

    private String export(Api api) throws Exception {
        String id = api.post("/api/v1/data/exports", Map.of("parts", Arrays.asList(Transfer.Part.values()))).expect(202).json().path("id").asString();
        eventually(() -> Set.of("COMPLETED", "FAILED").contains(api.get("/api/v1/data/transfers/" + id).json().path("status").asString()));
        String url = api.post("/api/v1/data/transfers/" + id + "/download-link", null).expect(200).json().path("url").asString();
        byte[] zip = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(api.baseUrl()).resolve(URI.create(url).getPath())).build(), HttpResponse.BodyHandlers.ofByteArray()).body();
        StringBuilder text = new StringBuilder();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.getName().endsWith(".jsonl")) text.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return text.toString();
    }

    @Test
    void live_updates_name_visible_objects_only() throws Exception {
        String stranger = patient(2, south);
        Api nurse = user(Role.MEMBER, profile("Ward north", ward()));
        BlockingQueue<String> events = new LinkedBlockingQueue<>();
        String ticket = nurse.post("/api/v1/me/ws-ticket", null).expect(200).json().path("ticket").asString();
        HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create(anonymous.baseUrl().replace("http", "ws") + "/ws/ontology?ticket=" + ticket), new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                events.add(data.toString());
                socket.request(1);
                return null;
            }
        }).join();
        String received = null;
        for (int i = 0; i < 50 && received == null; i++) {
            publisher.publish(tenant.id(), ObjectChangeEvent.of("UPDATED", UUID.fromString(stranger), "Patient"));
            publisher.publish(tenant.id(), ObjectChangeEvent.of("UPDATED", UUID.fromString(patient), "Patient"));
            received = events.poll(100, TimeUnit.MILLISECONDS);
        }
        assertThat(received).contains(patient);
        assertThat(events).noneMatch(e -> e.contains(stranger));
    }

    @Test
    void profiles_are_managed_by_owners_and_checked() {
        Api admin = newUser(tenant, Role.ADMIN);
        admin.post("/api/v1/data-profiles", Map.of("name", "x", "rules", Map.of())).expect(403);
        admin.get("/api/v1/data-profiles").expect(200);
        assertThat(tenant.api().post("/api/v1/data-profiles", Map.of("name", "x", "rules", Map.of("types", Map.of("Nurse", Map.of("level", "READ"))))).expect(422).body()).contains("no object type Nurse");
        assertThat(tenant.api().post("/api/v1/data-profiles", Map.of("name", "x", "rules", Map.of("types", Map.of("Condition", Map.of("rows", Map.of("path", List.of("managed_by"), "objects", List.of(north))))))).expect(422).body())
                .contains("does not lead");
        assertThat(tenant.api().post("/api/v1/data-profiles", Map.of("name", "x", "rules", Map.of("types", Map.of("Patient", Map.of("rows", Map.of("property", "city", "values", List.of("Basel"))))))).expect(422).body()).contains("encrypted");
        String id = profile("Women", Map.of("types", Map.of("Patient", Map.of("rows", Map.of("property", "sex", "values", List.of("female"))))));
        w.object("Patient", Map.of("sex", "male"));
        Api user = user(Role.VIEWER, id);
        assertThat(count(user, "Patient")).isEqualTo(1);
        tenant.api().delete("/api/v1/data-profiles/" + id).expect(409);

        // The default applies to everybody without a profile, at once, and API keys show what their creator sees
        String keySecret = newUser(tenant, Role.ADMIN).post("/api/v1/api-keys", Map.of("name", "lab", "scopes", List.of("objects:read"))).expect(201).json().path("secret").asString();
        assertThat(admin.get("/api/v1/objects/" + condition).body()).contains("Xanthelasma");
        tenant.api().put("/api/v1/settings/default-data-profile", Map.of("profileId", profile("Reception", RECEPTION))).expect(204);
        assertThat(admin.get("/api/v1/objects/" + condition).body()).doesNotContain("Xanthelasma");
        assertThat(anonymous.withToken(keySecret).get("/api/v1/objects/" + condition).body()).doesNotContain("Xanthelasma");
        tenant.api().put("/api/v1/settings/default-data-profile", new HashMap<>()).expect(204);
        assertThat(admin.get("/api/v1/objects/" + condition).body()).contains("Xanthelasma");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM audit_events WHERE tenant_id = ? AND event_type LIKE '%DATA_PROFILE%'", Long.class, tenant.id())).isGreaterThan(4);
    }
}
