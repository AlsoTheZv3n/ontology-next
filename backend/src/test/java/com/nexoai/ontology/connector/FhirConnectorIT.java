package com.nexoai.ontology.connector;

import com.nexoai.ontology.support.StubServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A FHIR server with invented patients, and the switch that keeps real ones out. */
class FhirConnectorIT extends ConnectorTest {

    private static final int PATIENTS = 60;

    /** Type -> id -> resource, in the order in which the server returns them. */
    private final Map<String, Map<String, Map<String, Object>>> resources = new java.util.TreeMap<>();
    private final StubServer server = new StubServer();
    private String clock = "2026-01-01T08:00:00Z";
    private int searchLimit = Integer.MAX_VALUE;

    @BeforeEach
    void data() {
        put("Organization", "o1", Map.of("name", "Hospital"));
        put("Practitioner", "d1", Map.of("name", List.of(Map.of("prefix", List.of("Dr."), "given", List.of("Eva"), "family", "Doctor"))));
        for (int i = 0; i < PATIENTS; i++) {
            String p = "Patient/p" + i;
            put("Patient", "p" + i, Map.of("identifier", List.of(Map.of("value", "uuid-" + i), Map.of("type", coded("x", "MR", null), "value", "MR-" + i)),
                    "name", List.of(Map.of("use", "official", "given", List.of("Given" + i, "B."), "family", "Family" + i)), "birthDate", (1940 + i) + "-02-03", "gender", i % 2 == 0 ? "female" : "male",
                    "managingOrganization", ref("Organization/o1")));
            put("Encounter", "e" + i, Map.of("status", "finished", "class", Map.of("code", "AMB"), "subject", ref(p), "period", Map.of("start", "2025-03-01T09:00:00+01:00"),
                    "participant", List.of(Map.of("individual", ref("Practitioner/d1")))));
            put("Condition", "c" + i, Map.of("subject", ref(p), "encounter", ref(server.url("/fhir/Encounter/e" + i)), "onsetDateTime", "2025-03-01",
                    "code", coded("http://hl7.org/fhir/sid/icd-10", i % 3 == 0 ? "E11.9" : "I10", i % 3 == 0 ? "Type 2 diabetes" : "Hypertension")));
            put("Observation", "l" + i, Map.of("status", "final", "subject", ref(p), "effectiveDateTime", "2025-03-01T09:30:00+01:00",
                    "code", coded("http://loinc.org", "4548-4", "Hemoglobin A1c"), "valueQuantity", Map.of("value", 5 + i / 10.0, "unit", "%", "code", "%")));
            put("MedicationRequest", "m" + i, Map.of("status", "active", "intent", "order", "subject", ref(p), "encounter", ref("Encounter/e" + i), "authoredOn", "2025-03-01",
                    "medicationCodeableConcept", coded("http://www.whocc.no/atc", "A10BA02", "metformin")));
        }
        put("Observation", "s1", Map.of("status", "final", "subject", ref("Patient/p1"), "effectiveDateTime", "2025-03-01", "code", coded("http://loinc.org", "72166-2", "Smoking status"),
                "valueCodeableConcept", coded("http://snomed.info/sct", "266919005", "Never smoked")));
        put("Observation", "b1", Map.of("status", "final", "subject", ref("Patient/p1"), "effectiveDateTime", "2025-03-01", "code", coded("http://loinc.org", "85354-9", "Blood pressure"),
                "component", List.of(Map.of("code", coded("http://loinc.org", "8480-6", "Systolic"), "valueQuantity", Map.of("value", 120, "unit", "mmHg", "code", "mm[Hg]")),
                        Map.of("code", coded("http://loinc.org", "8462-4", "Diastolic"), "valueQuantity", Map.of("value", 80, "unit", "mmHg", "code", "mm[Hg]")))));
        server.answer(request -> answer(java.net.URI.create(request.path())));
        tenant.api().post("/api/v1/templates/fhir/install", null).expect(200);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private void put(String type, String id, Map<String, ?> content) {
        Map<String, Object> resource = new HashMap<>(content);
        resource.put("resourceType", type);
        resource.put("id", id);
        resource.put("meta", Map.of("lastUpdated", clock));
        resources.computeIfAbsent(type, t -> new java.util.LinkedHashMap<>()).put(id, resource);
    }

    private static Map<String, String> ref(String target) {
        return Map.of("reference", target);
    }

    private static Map<String, Object> coded(String system, String code, String display) {
        return Map.of("coding", List.of(display == null ? Map.of("system", system, "code", code) : Map.of("system", system, "code", code, "display", display)));
    }

    /** Pages of 25, whatever was asked for, with a {@code next} link as HAPI builds it. Like HAPI, it can end a search early. */
    private StubServer.Answer answer(java.net.URI address) {
        String path = address.getPath();
        Map<String, String> query = new HashMap<>();
        if (address.getQuery() != null) for (String pair : address.getQuery().split("&")) query.put(pair.split("=")[0], pair.split("=", 2)[1]);
        if (path.equals("/fhir/metadata")) return json(200, Map.of("resourceType", "CapabilityStatement", "fhirVersion", "4.0.1", "software", Map.of("name", "Stub")));
        int from = Integer.parseInt(query.getOrDefault("from", "0"));
        String since = query.getOrDefault("_lastUpdated", "ge").substring(2), type = path.substring("/fhir/".length());
        if (query.containsKey("_lastUpdated") && since.compareTo("2030") > 0) {
            return json(400, Map.of("resourceType", "OperationOutcome", "issue", List.of(Map.of("severity", "error", "diagnostics", "That is in the future"))));
        }
        List<Map<String, Object>> found = resources.getOrDefault(type, Map.of()).values().stream().filter(r -> ((Map<?, ?>) r.get("meta")).get("lastUpdated").toString().compareTo(since) >= 0).toList();
        if (query.containsKey("_summary")) return json(200, Map.of("resourceType", "Bundle", "type", "searchset", "total", found.size()));
        if (found.size() > searchLimit) found = found.subList(0, searchLimit);
        List<Object> links = new ArrayList<>(List.of(Map.of("relation", "self", "url", server.url(path))));
        if (from + 25 < found.size()) links.add(Map.of("relation", "next", "url", server.url("/fhir/" + type + "?from=" + (from + 25) + (since.isEmpty() ? "" : "&_lastUpdated=ge" + since))));
        return json(200, Map.of("resourceType", "Bundle", "type", "searchset", "link", links,
                "entry", found.subList(from, Math.min(from + 25, found.size())).stream().map(r -> Map.of("resource", r)).toList()));
    }

    private StubServer.Answer json(int status, Object body) {
        return new StubServer.Answer(status, mapper.writeValueAsString(body), Map.of());
    }

    private Map<String, Object> body(Map<String, ?> more) {
        Map<String, Object> source = new HashMap<>(Map.of("apiName", "hospital", "connectorType", "FHIR", "config", Map.of("url", server.url("/fhir/"), "authToken", "secret-token")));
        source.putAll(more);
        return source;
    }

    private String synthetic() {
        tenant.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        return tenant.api().post("/api/v1/connectors", body(Map.of("synthetic", true))).expect(201).json().path("id").asString();
    }

    @Test
    void medical_data_is_refused_until_someone_declares_it_as_invented() {
        assertThat(tenant.api().get("/api/v1/settings/medical-data").json().path("policy").asString()).isEqualTo("BLOCKED");
        assertThat(tenant.api().post("/api/v1/connectors", body(Map.of("synthetic", true))).expect(403).body()).contains("does not accept medical data");
        assertThat(tenant.api().post("/api/v1/objects", Map.of("objectType", "Condition", "properties", Map.of("text", "x"))).expect(403).body()).contains("does not accept medical data");
        tenant.api().post("/api/v1/objects", Map.of("objectType", "Organization", "properties", Map.of("name", "Hospital"))).expect(201);

        tenant.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        assertThat(tenant.api().post("/api/v1/connectors", body(Map.of())).expect(403).body()).contains("marked as synthetic");
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "lab", "connectorType", "PUSH")).expect(201);
        assertThat(tenant.api().post("/api/v1/objects/batch", Map.of("source", "lab", "items", List.of(Map.of("objectType", "Condition", "externalId", "1", "properties", Map.of("text", "x")))))
                .expect(200).body()).contains("marked as synthetic").contains("\"rejected\":1");

        assertThat(platformAdmin().put("/api/admin/tenants/" + tenant.id() + "/medical-data", Map.of("policy", "REAL")).expect(409).body()).contains("MEDICAL_REAL_DATA");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM audit_events WHERE tenant_id = ? AND event_type = 'MEDICAL_DATA_POLICY_CHANGED'", Long.class, tenant.id())).isOne();
    }

    @Test
    void a_full_load_leaves_no_dangling_link() {
        String id = synthetic();
        assertThat(tenant.api().post("/api/v1/connectors/" + id + "/test", null).expect(200).json().path("message").asString()).isEqualTo("Stub answers with FHIR 4.0.1");
        long start = System.nanoTime();
        JsonNode run = sync(id, Map.of());
        assertThat(run.path("status").asString() + " " + run.path("rejected").asInt()).as(run.toString()).isEqualTo("SUCCESS 0");
        System.out.printf("FHIR: %d resources in %d ms%n", run.path("read").asInt(), (System.nanoTime() - start) / 1_000_000);
        assertThat(List.of(count("Patient"), count("Encounter"), count("Condition"), count("MedicationRequest"), count("Observation"), count("Concept")))
                .containsExactly((long) PATIENTS, (long) PATIENTS, (long) PATIENTS, (long) PATIENTS, 1L, 7L);
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM pending_links WHERE tenant_id = ?", Long.class, tenant.id())).isZero();

        JsonNode patient = w.search("Patient", "filter: {property: \"identifier\", operator: EQUALS, value: \"MR-1\"}").at("/items/0");
        assertThat(patient.path("properties").toString()).contains("\"familyName\":\"Family1\"", "\"givenName\":\"Given1 B.\"", "\"birthDate\":\"1941-02-03\"", "\"birthYear\":1941", "\"sex\":\"male\"");
        String linked = tenant.api().graphql("query($id: ID!) { getObject(id: $id) { conditions: links(linkType: \"condition_of\", direction: INCOMING) { object { properties links(linkType: \"diagnosed_in\") { object { objectType } } } } } }",
                Map.of("id", patient.path("id").asString())).data("getObject").toString();
        assertThat(linked).contains("\"code\":\"I10\"", "\"objectType\":\"Encounter\"");
        assertThat(w.search("Condition", "filter: {property: \"code\", operator: EQUALS, value: \"E11.9\"}").path("totalCount").asInt()).isEqualTo(20);
        JsonNode values = tenant.api().get("/api/v1/objects/" + patient.path("id").asString() + "/metrics").expect(200).json();
        assertThat(values.valueStream().map(m -> m.at("/metric/apiName").asString() + " " + m.at("/latest/value").asString() + " " + m.at("/latest/unit").asString() + " " + m.at("/latest/reference").asString()).toList())
                .containsExactlyInAnyOrder("loinc_4548_4 5.1 % Observation/l1", "loinc_8480_6 120 mm[Hg] Observation/b1", "loinc_8462_4 80 mm[Hg] Observation/b1");
        assertThat(tenant.api().get("/api/v1/metrics?objectType=Patient").json().get(0).path("sensitivity").asString()).isEqualTo("CLINICAL");
    }

    @Test
    void a_search_that_the_server_ends_early_is_continued() {
        resources.get("Condition").clear();
        for (int i = 0; i < 40; i++) {
            clock = "2026-01-01T09:%02d:00Z".formatted(i);
            put("Condition", "x" + i, Map.of("subject", ref("Patient/p" + i), "code", coded("http://hl7.org/fhir/sid/icd-10", "I10", "Hypertension")));
        }
        resources.get("Organization").clear();
        searchLimit = 15;
        tenant.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        String id = tenant.api().post("/api/v1/connectors", body(Map.of("synthetic", true, "config", Map.of("url", server.url("/fhir"), "authToken", "t", "resourceTypes", List.of("Condition"))))).expect(201).json().path("id").asString();
        assertThat(sync(id, Map.of()).path("status").asString()).isEqualTo("SUCCESS");
        assertThat(count("Condition")).isEqualTo(40);

        // Nothing is deleted if the server withholds records for good
        clock = "2026-01-02T08:00:00Z";
        for (int i = 0; i < 40; i++) put("Condition", "x" + i, Map.of("subject", ref("Patient/p" + i), "code", coded("http://hl7.org/fhir/sid/icd-10", "I10", "Hypertension")));
        JsonNode failed = sync(id, Map.of("full", true));
        assertThat(failed.path("status").asString() + " " + failed.path("error").asString()).contains("15 of 40 records of the type Condition");
        assertThat(count("Condition")).isEqualTo(40);
    }

    @Test
    void later_loads_read_only_what_changed() {
        String id = synthetic();
        sync(id, Map.of());
        clock = "2026-01-02T08:00:00Z";
        put("Patient", "p1", Map.of("name", List.of(Map.of("family", "Married")), "gender", "male"));
        put("Observation", "l1b", Map.of("status", "final", "subject", ref("Patient/p1"), "effectiveDateTime", "2025-09-01", "code", coded("http://loinc.org", "4548-4", "Hemoglobin A1c"),
                "valueQuantity", Map.of("value", 6.4, "unit", "%", "code", "%")));
        JsonNode second = sync(id, Map.of());
        // The newest ones of each type are read again, because several can have the same time
        assertThat(second.path("created").asInt() + " " + second.path("updated").asInt()).as(second.toString()).isEqualTo("1 1");
        assertThat(server.requests().getLast().path()).contains("_lastUpdated=ge2026-01-01");
        assertThat(w.search("Patient", "filter: {property: \"familyName\", operator: EQUALS, value: \"Married\"}").path("totalCount").asInt()).isOne();

        resources.get("Condition").remove("c5");
        assertThat(sync(id, Map.of()).path("deleted").asInt()).isZero();
        assertThat(sync(id, Map.of("full", true)).path("deleted").asInt()).isOne();
        assertThat(count("Condition")).isEqualTo(PATIENTS - 1);
    }

    @Test
    void two_servers_share_the_codes_and_errors_are_explained() {
        sync(synthetic(), Map.of());
        String second = tenant.api().post("/api/v1/connectors", body(Map.of("apiName", "clinic", "synthetic", true))).expect(201).json().path("id").asString();
        JsonNode run = sync(second, Map.of());
        assertThat(run.path("status").asString()).as(run.toString() + tenant.api().get("/api/v1/connectors/" + second + "/rejected-records").body()).isEqualTo("SUCCESS");
        assertThat(count("Concept")).isEqualTo(7);
        ownerJdbc.update("UPDATE data_source_definitions SET sync_cursor = '{\"Organization\": \"2031-01-01T00:00:00Z\"}' WHERE id = ?::uuid", second);
        assertThat(sync(second, Map.of()).path("error").asString()).contains("HTTP 400", "That is in the future");
    }
}
