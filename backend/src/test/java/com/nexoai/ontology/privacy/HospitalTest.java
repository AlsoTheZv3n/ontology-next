package com.nexoai.ontology.privacy;

import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.nexoai.ontology.support.Workspace.eventually;

/** A workspace with invented patients, and every way to read them. */
abstract class HospitalTest extends IntegrationTest {

    /** Occur in identifying values only. */
    static final List<String> NAMES = List.of("Zwingliweg", "Adalberta", "MRN-", "1951-02-03", "Kuhgasse");
    /** Occur in clinical values only. */
    static final List<String> DIAGNOSES = List.of("Xanthelasma", "7.125", "remission");

    protected TestTenant tenant;
    protected Workspace w;
    protected String patient, condition, north, south;

    @BeforeEach
    void hospital() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        tenant.api().post("/api/v1/templates/fhir/install", null).expect(200);
        tenant.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        tenant.api().post("/api/v1/metrics", Map.of("apiName", "hba1c", "displayName", "HbA1c", "objectType", "Patient", "sensitivity", "CLINICAL")).expect(201);
        north = w.object("Organization", Map.of("name", "North"));
        south = w.object("Organization", Map.of("name", "South"));
        patient = patient(1, north);
        condition = condition(patient, "Xanthelasma");
    }

    protected String patient(int i, String organization) {
        String id = w.object("Patient", Map.of("identifier", "MRN-" + i, "familyName", "Zwingliweg" + i, "givenName", "Adalberta", "birthDate", "1951-02-03", "birthYear", 1951, "sex", "female", "street", "Kuhgasse " + i));
        w.link("managed_by", id, organization);
        return id;
    }

    protected String condition(String ofPatient, String text) {
        String id = w.object("Condition", Map.of("text", text, "clinicalStatus", "remission"));
        w.link("condition_of", id, ofPatient);
        return id;
    }

    /** By name as the application calls it, such as {@code GET /api/v1/objects/{id}}, {@code query searchObjects}, or {@code field links} for a field of an object. */
    protected Map<String, Function<Api, Api.Response>> reads() {
        Api owner = tenant.api();
        owner.post("/api/v1/objects/" + patient + "/comments", Map.of("content", "Zwingliweg has Xanthelasma")).expect(201);
        owner.post("/api/v1/observations/batch", Map.of("items", List.of(Map.of("objectId", patient, "metric", "hba1c", "end", "2025-03-01", "value", 7.125)))).expect(200);
        for (String type : List.of("Condition", "Patient")) {
            owner.graphql("mutation { registerActionType(input: {apiName: \"close" + type + "\", displayName: \"Close\", targetObjectType: \"" + type + "\", requiresApproval: " + type.equals("Patient") + "}) { id } }", Map.of()).data("registerActionType");
        }
        owner.graphql("mutation { executeAction(actionType: \"closeCondition\", objectId: \"" + condition + "\", params: {text: \"Xanthelasma acuta\"}) { status } }", Map.of()).data("executeAction");
        owner.graphql("mutation { executeAction(actionType: \"closePatient\", objectId: \"" + patient + "\", params: {street: \"Kuhgasse 99\"}) { status } }", Map.of()).data("executeAction");
        owner.put("/api/v1/objects?objectType=Patient&externalId=x1", Map.of("identifier", "MRN-2", "familyName", "Zwingliweg2")).expect(200);
        String workflow = owner.post("/api/v1/workflows", Map.of("name", "w", "trigger", Map.of("type", "OBJECT_CREATED", "objectType", "Condition"),
                "steps", List.of(Map.of("type", "LOG", "message", "New: ${trigger.object.properties.text}")))).expect(201).json().path("id").asString();
        condition(patient, "Xanthelasma chronica");
        eventually(() -> owner.get("/api/v1/workflows/" + workflow + "/runs").json().at("/0/status").asString("").equals("COMPLETED"));
        String run = owner.get("/api/v1/workflows/" + workflow + "/runs").json().at("/0/id").asString();
        String source = owner.post("/api/v1/connectors", Map.of("apiName", "clinic", "connectorType", "PUSH", "synthetic", true)).expect(201).json().path("id").asString();
        ownerJdbc.update("INSERT INTO rejected_records (tenant_id, data_source_id, external_id, record, reasons) VALUES (?, ?::uuid, 'r1', '{\"name\": \"Zwingliweg\", \"text\": \"Xanthelasma\"}', '[]')", tenant.id(), source);
        ownerJdbc.update("INSERT INTO cdc_dead_letter_queue (tenant_id, stream_key, record_id, event_data, error_message) VALUES (?, 's', 'r', '{\"name\": \"Zwingliweg\", \"text\": \"Xanthelasma\"}', 'e')", tenant.id());
        ownerJdbc.update("INSERT INTO agent_sessions (tenant_id, id, created_by) VALUES (?, ?::uuid, 'x')", tenant.id(), patient);
        ownerJdbc.update("INSERT INTO agent_audit_log (tenant_id, session_id, performed_by, user_message, agent_response) VALUES (?, ?::uuid, 'x', 'Zwingliweg?', 'Xanthelasma')", tenant.id(), patient);
        ownerJdbc.update("""
                INSERT INTO resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type, confidence, features)
                SELECT a.tenant_id, a.object_type_id, a.id, b.id, 'FUZZY', 0.9, '{}' FROM ontology_objects a JOIN ontology_objects b ON b.object_type_id = a.object_type_id AND a.id < b.id WHERE a.id = ?::uuid OR b.id = ?::uuid
                ON CONFLICT DO NOTHING""", patient, patient);

        Map<String, Function<Api, Api.Response>> reads = new LinkedHashMap<>();
        String o = "/api/v1/objects/" + patient;
        Map.ofEntries(Map.entry("objects/{id}", o), Map.entry("objects", "/api/v1/objects?objectType=Patient&externalId=x1"), Map.entry("objects/{id}/transitions", o + "/transitions"),
                Map.entry("objects/{id}/metrics", o + "/metrics"), Map.entry("objects/{id}/observations", o + "/observations?metric=hba1c"), Map.entry("objects/{objectId}/comments", o + "/comments"),
                Map.entry("observations", "/api/v1/observations?objectId=" + patient + "&metric=hba1c"), Map.entry("lineage/{objectId}", "/api/v1/lineage/" + condition),
                Map.entry("lineage/{objectId}/{propertyName}", "/api/v1/lineage/" + condition + "/text"), Map.entry("resolution/pending", "/api/v1/resolution/pending"),
                Map.entry("connectors/{id}/rejected-records", "/api/v1/connectors/" + source + "/rejected-records"), Map.entry("cdc/dlq", "/api/v1/cdc/dlq"),
                Map.entry("workflows/{id}/runs", "/api/v1/workflows/" + workflow + "/runs"), Map.entry("workflows/runs/{runId}", "/api/v1/workflows/runs/" + run))
                .forEach((name, path) -> reads.put("GET /api/v1/" + name, api -> api.get(path)));
        reads.put("POST /api/v1/screen", api -> api.post("/api/v1/screen", Map.of("objectType", "Patient", "columns", List.of(Map.of("metric", "hba1c")))));
        reads.put("POST /api/v1/reporting/aggregate", api -> api.post("/api/v1/reporting/aggregate", Map.of("objectType", "Condition", "operation", "COUNT", "groupBy", "text")));
        Map<String, Object> women = Map.of("criteria", List.of(Map.of("kind", "SEX", "values", List.of("female"))));
        reads.put("POST /api/v1/cohorts/runs", api -> api.post("/api/v1/cohorts/runs", Map.of("definition", women)));
        reads.put("POST /api/v1/cohorts/members", api -> api.post("/api/v1/cohorts/members", Map.of("definition", women, "asOf", "2026-01-01")));
        String fields = "{ id properties }";
        Map.ofEntries(Map.entry("searchObjects", "(objectType: \"Patient\") { items " + fields + " }"), Map.entry("getObject", "(id: \"" + condition + "\") " + fields),
                Map.entry("traverseLinks", "(objectId: \"" + condition + "\", linkType: \"condition_of\") " + fields),
                Map.entry("aggregateObjects", "(objectType: \"Condition\", operation: COUNT, groupBy: \"text\") { group count }"),
                Map.entry("semanticSearch", "(query: \"diabetes\", objectType: \"Condition\") { similarity object " + fields + " }"),
                Map.entry("loadObjectGraph", "(rootObjectId: \"" + patient + "\") { nodes { label properties } }"),
                Map.entry("findPath", "(fromObjectId: \"" + condition + "\", toObjectId: \"" + patient + "\") { label properties }"),
                Map.entry("getObjectHistory", "(objectId: \"" + patient + "\") { version properties }"),
                Map.entry("getObjectAsOf", "(objectId: \"" + condition + "\", asOf: \"" + Instant.now().plusSeconds(60) + "\") " + fields),
                Map.entry("diffObject", "(objectId: \"" + condition + "\", from: \"2020-01-01T00:00:00Z\", to: \"" + Instant.now().plusSeconds(60) + "\") { added removed changed }"),
                Map.entry("getActionLog", " { id params beforeState afterState }"), Map.entry("getPendingActions", " { id params beforeState afterState }"), Map.entry("getAgentAuditLog", " { userMessage agentResponse }"))
                .forEach((name, rest) -> reads.put("query " + name, api -> api.graphql("{ " + name + rest + " }", Map.of())));
        Map.of("totalCount", "{ searchObjects(objectType: \"Patient\") { totalCount } }",
                "linkedObjects", "{ getObject(id: \"" + patient + "\") { linkedObjects(linkType: \"condition_of\", direction: INCOMING) " + fields + " } }",
                "links", "{ getObject(id: \"" + condition + "\") { links(linkType: \"condition_of\") { object " + fields + " } } }",
                "observations", "{ getObject(id: \"" + patient + "\") { observations(metric: \"hba1c\") { value } } }")
                .forEach((name, query) -> reads.put("field " + name, api -> api.graphql(query, Map.of())));
        return reads;
    }
}
