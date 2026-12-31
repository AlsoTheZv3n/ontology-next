package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** Cohorts over 1000 invented patients. What is expected is counted from the list that the patients are made of. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CohortIT extends IntegrationTest {

    private static final String ICD = "http://hl7.org/fhir/sid/icd-10", ATC = "http://www.whocc.no/atc", SNOMED = "http://snomed.info/sct";
    private static final LocalDate DAY = LocalDate.of(2026, 1, 1);

    private record Condition(String system, String code, String status, String verification, String onset) {}

    private record Medication(String code, String status, String date) {}

    private record Value(double value, String date) {}

    private record Person(int number, int born, String sex, String ward, List<Condition> conditions, List<Medication> medications, List<Value> hba1c) {
        int age() {
            return DAY.getYear() - born;
        }

        boolean has(Predicate<Condition> condition) {
            return conditions.stream().filter(c -> !"refuted".equals(c.verification())).anyMatch(condition);
        }

        boolean takes(Predicate<Medication> medication) {
            return medications.stream().anyMatch(medication);
        }

        /** The last value since a day. */
        Double last(LocalDate since) {
            return hba1c.stream().filter(v -> LocalDate.parse(v.date()).isAfter(since)).reduce((a, b) -> b).map(Value::value).orElse(null);
        }
    }

    private static final List<Person> PEOPLE = IntStream.range(0, 1000).mapToObj(i -> {
        List<Condition> conditions = new ArrayList<>();
        if (i % 4 == 0) conditions.add(new Condition(ICD, "E11.9", i % 8 == 0 ? "resolved" : "active", "confirmed", "2020-03-0" + (1 + i % 9)));
        if (i % 9 == 0) conditions.add(new Condition(ICD, "E11.65", "active", "confirmed", "2025-06-01"));
        if (i % 5 == 0) conditions.add(new Condition(ICD, "E10.1", "active", "confirmed", "2015-01-01"));
        if (i % 50 == 7) conditions.add(new Condition(ICD, "E11.9", "active", "refuted", "2024-01-01"));
        if (i % 10 == 3) conditions.add(new Condition(SNOMED, "44054006", "active", "confirmed", "2021-01-01"));
        if (i % 25 == 1) conditions.add(new Condition(SNOMED, "421750000", "active", "confirmed", "2022-01-01"));
        List<Medication> medications = new ArrayList<>();
        if (i % 6 == 0) medications.add(new Medication("A10BA02", i % 12 == 0 ? "active" : "stopped", "2025-02-01"));
        if (i % 14 == 0) medications.add(new Medication("A10BD07", "active", "2024-02-01"));
        if (i % 3 == 0) medications.add(new Medication("C10AA05", "active", "2024-02-01"));
        List<Value> values = new ArrayList<>();
        if (i % 2 == 0) values.add(new Value(9.5, "2023-05-01"));
        if (i % 3 == 0) values.add(new Value(5 + i % 50 / 10.0, "2025-0" + (1 + i % 9) + "-15"));
        return new Person(i, 1930 + i % 91, i % 7 < 4 ? "female" : "male", i % 3 == 0 ? "north" : "south", conditions, medications, values);
    }).toList();

    private TestTenant tenant;
    private String north;

    @BeforeAll
    void patients() {
        createClient();
        tenant = newTenant();
        Api api = tenant.api();
        api.post("/api/v1/templates/fhir/install", null).expect(200);
        api.put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        api.post("/api/v1/metrics", Map.of("apiName", "hba1c", "displayName", "HbA1c", "objectType", "Patient", "sensitivity", "CLINICAL")).expect(201);
        List<Map<String, Object>> items = new ArrayList<>();
        for (String ward : List.of("north", "south")) items.add(Map.of("objectType", "Organization", "externalId", ward, "properties", Map.of("name", ward)));
        // 421750000 is a kind of 44054006, which is a kind of 73211009
        items.add(concept(SNOMED, "73211009", null));
        items.add(concept(SNOMED, "44054006", "73211009"));
        items.add(concept(SNOMED, "421750000", "44054006"));
        for (String code : List.of("E11.9", "E11.65", "E10.1")) items.add(concept(ICD, code, null));
        List<Map<String, Object>> values = new ArrayList<>();
        for (Person p : PEOPLE) {
            String id = "p" + p.number();
            items.add(Map.of("objectType", "Patient", "externalId", id, "properties", Map.of("identifier", "MRN-" + p.number(), "familyName", "Family" + p.number(), "birthYear", p.born(), "sex", p.sex()),
                    "links", List.of(Map.of("linkType", "managed_by", "targetExternalId", p.ward()))));
            int n = 0;
            for (Condition c : p.conditions()) items.add(Map.of("objectType", "Condition", "externalId", id + "c" + n++, "properties", Map.of("code", Map.of("system", c.system(), "code", c.code()),
                    "clinicalStatus", c.status(), "verificationStatus", c.verification(), "onsetDate", c.onset()), "links", List.of(Map.of("linkType", "condition_of", "targetExternalId", id))));
            for (Medication m : p.medications()) items.add(Map.of("objectType", "MedicationRequest", "externalId", id + "m" + n++, "properties", Map.of("code", Map.of("system", ATC, "code", m.code()),
                    "status", m.status(), "prescribedOn", m.date()), "links", List.of(Map.of("linkType", "prescribed_to", "targetExternalId", id))));
            for (Value v : p.hba1c()) values.add(Map.of("objectType", "Patient", "externalId", id, "metric", "hba1c", "end", v.date(), "value", v.value(), "unit", "%"));
        }
        for (int from = 0; from < items.size(); from += 1000) assertThat(api.post("/api/v1/objects/batch", Map.of("items", items.subList(from, Math.min(items.size(), from + 1000)))).expect(200).json().path("rejected").asInt()).isZero();
        for (int from = 0; from < values.size(); from += 1000) api.post("/api/v1/observations/batch", Map.of("items", values.subList(from, Math.min(values.size(), from + 1000)))).expect(200);
        north = api.get("/api/v1/objects?objectType=Organization&externalId=north").expect(200).json().path("id").asString();
    }

    private static Map<String, Object> concept(String system, String code, String broader) {
        Map<String, Object> item = new HashMap<>(Map.of("objectType", "Concept", "externalId", system + "|" + code, "properties", Map.of("key", system + "|" + code, "system", system, "code", code)));
        if (broader != null) item.put("links", List.of(Map.of("linkType", "narrower_than", "targetExternalId", system + "|" + broader)));
        return item;
    }

    private static Map<String, Object> definition(Map<?, ?>... criteria) {
        return Map.of("criteria", List.of(criteria));
    }

    private static JsonNode run(Api api, Map<String, Object> definition) {
        return api.post("/api/v1/cohorts/runs", Map.of("definition", definition, "asOf", DAY.toString())).expect(201).json();
    }

    private record Reference(Map<String, Object> definition, Predicate<Person> expected, int count) {}

    /** The counts are written down as well, so that a mistake in the predicate does not go unnoticed. */
    private static final Map<String, Reference> REFERENCES = Map.of(
            "type 2 diabetes in ICD-10", new Reference(definition(Map.of("kind", "CONDITION", "codes", List.of("E11"))),
                    p -> p.has(c -> c.code().startsWith("E11")), 334),
            "diabetes in SNOMED CT, by its hierarchy", new Reference(definition(Map.of("kind", "CONDITION", "codes", List.of("73211009"))),
                    p -> p.has(c -> c.system().equals(SNOMED)), 140),
            "type 2 diabetes with a last HbA1c above 7 % within a year", new Reference(definition(Map.of("kind", "CONDITION", "codes", List.of("E11")),
                    Map.of("kind", "VALUE", "metric", "hba1c", "operator", "GREATER_THAN", "value", 7, "withinMonths", 12)),
                    p -> p.has(c -> c.code().startsWith("E11")) && p.last(DAY.minusMonths(12)) != null && p.last(DAY.minusMonths(12)) > 7, 97),
            "active diabetes without a drug against it", new Reference(definition(Map.of("kind", "CONDITION", "codes", List.of("E10", "E11"), "active", true), Map.of("kind", "MEDICATION", "codes", List.of("A10"), "absent", true)),
                    p -> p.has(c -> c.code().startsWith("E1") && c.status().equals("active")) && !p.takes(m -> m.code().startsWith("A10")), 258),
            "women from 40 to 65 without a value for a year", new Reference(definition(Map.of("kind", "SEX", "values", List.of("female")), Map.of("kind", "AGE", "from", 40, "to", 65),
                    Map.of("kind", "VALUE", "metric", "hba1c", "withinMonths", 12, "absent", true)),
                    p -> p.sex().equals("female") && p.age() >= 40 && p.age() <= 65 && p.last(DAY.minusMonths(12)) == null, 103));

    @Test
    void reference_cohorts_have_the_expected_size() {
        Map<String, Long> found = new HashMap<>(), expected = new HashMap<>(), written = new HashMap<>();
        REFERENCES.forEach((name, r) -> {
            JsonNode run = run(tenant.api(), r.definition());
            assertThat(run.path("population").asInt()).isEqualTo(1000);
            found.put(name, run.path("patients").asLong());
            expected.put(name, PEOPLE.stream().filter(r.expected()).count());
            written.put(name, (long) r.count());
        });
        assertThat(found).isEqualTo(expected);
        assertThat(expected).isEqualTo(written);
    }

    @Test
    void codes_include_the_more_specific_ones() {
        JsonNode nested = run(tenant.api(), definition(Map.of("kind", "CONDITION", "codes", List.of("44054006"))));
        assertThat(nested.at("/codes/0").valueStream().map(c -> c.path("code").asString())).containsExactly("421750000", "44054006");
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("44054006"), "subcodes", false))).isEqualTo(100);
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("44054006")))).isEqualTo(140);
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("421750000")))).isEqualTo(40);
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("E11.6")))).isEqualTo(112);
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("E116")))).as("some write it without the dot").isEqualTo(112);
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("E11"), "subcodes", false))).isZero();
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("4405")))).as("numbers of SNOMED CT are no hierarchy").isZero();
        assertThat(count(Map.of("kind", "CONDITION", "codes", List.of("E11"), "system", SNOMED))).isZero();
        assertThat(count(Map.of("kind", "MEDICATION", "codes", List.of("A10B"), "active", true, "withinMonths", 12))).isEqualTo((int) PEOPLE.stream().filter(p -> p.takes(m -> m.code().equals("A10BA02") && m.status().equals("active"))).count());
    }

    private int count(Map<String, Object> criterion) {
        return run(tenant.api(), definition(criterion)).path("patients").asInt();
    }

    @Test
    void an_answer_can_be_repeated() {
        Api api = tenant.api();
        Map<String, Object> definition = REFERENCES.get("active diabetes without a drug against it").definition();
        String id = api.post("/api/v1/cohorts", Map.of("name", "Untreated", "definition", definition)).expect(201).json().path("id").asString();
        api.post("/api/v1/cohorts", Map.of("name", "Untreated", "definition", definition)).expect(409);
        JsonNode first = api.post("/api/v1/cohorts/runs", Map.of("cohortId", id, "asOf", DAY.toString())).expect(201).json();
        assertThat(first.path("criteria").valueStream().map(JsonNode::asString)).containsExactly("active condition E10 or E11, including more specific codes", "no medication A10, including more specific codes");
        assertThat(first.path("dataAt").asString()).isNotEmpty();
        assertThat(first.path("definition")).isEqualTo(mapper.valueToTree(definition));
        JsonNode again = api.post("/api/v1/cohorts/runs", Map.of("definition", first.path("definition"), "asOf", first.path("asOf"))).expect(201).json();
        assertThat(again.path("fingerprint")).isEqualTo(first.path("fingerprint"));
        assertThat(run(api, definition(Map.of("kind", "SEX", "values", List.of("male")))).path("fingerprint")).isNotEqualTo(first.path("fingerprint"));
        // A change of the definition does not change what was answered
        api.put("/api/v1/cohorts/" + id, Map.of("name", "Men", "definition", definition(Map.of("kind", "SEX", "values", List.of("male"))))).expect(200);
        assertThat(api.get("/api/v1/cohorts/runs?cohortId=" + id).expect(200).json().at("/0/definition")).isEqualTo(first.path("definition"));
        api.delete("/api/v1/cohorts/" + id).expect(204);
        assertThat(api.get("/api/v1/cohorts/runs?cohortId=" + id).json().size()).isZero();
    }

    @Test
    void a_run_takes_less_than_two_seconds() {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            REFERENCES.values().forEach(r -> {
                long start = System.nanoTime();
                run(tenant.api(), r.definition());
                times.add((System.nanoTime() - start) / 1_000_000);
            });
        }
        times.sort(null);
        System.out.println("COHORTS: 1000 patients: median " + times.get(times.size() / 2) + " ms, p95 " + times.get(times.size() * 95 / 100) + " ms");
        assertThat(times.get(times.size() * 95 / 100)).isLessThan(2000);
    }

    @Test
    void only_some_see_the_patients_and_small_numbers() {
        Api member = newUser(tenant, Role.MEMBER), admin = newUser(tenant, Role.ADMIN);
        Map<String, Object> few = definition(Map.of("kind", "CONDITION", "codes", List.of("E11")), Map.of("kind", "AGE", "from", 80), Map.of("kind", "SEX", "values", List.of("male")), Map.of("kind", "MEDICATION", "codes", List.of("A10BA02")));
        int exact = run(member, few).path("patients").asInt();
        assertThat(exact).isBetween(1, 9);
        admin.put("/api/v1/settings/cohorts", Map.of("minimumCount", 10)).expect(403);
        tenant.api().put("/api/v1/settings/cohorts", Map.of("minimumCount", 10)).expect(200);
        JsonNode hidden = run(member, few);
        assertThat(hidden.path("patients").isNull() && hidden.path("fingerprint").isNull()).isTrue();
        assertThat(hidden.path("fewerThan").asInt()).isEqualTo(10);
        assertThat(run(member, definition(Map.of("kind", "SEX", "values", List.of("male")))).path("patients").asInt()).isGreaterThan(10);
        assertThat(run(admin, few).path("patients").asInt()).isEqualTo(exact);
        assertThat(member.get("/api/v1/cohorts/runs").expect(200).json().valueStream().filter(r -> r.path("definition").equals(hidden.path("definition")))).allMatch(r -> r.path("patients").isNull());
        tenant.api().put("/api/v1/settings/cohorts", Map.of("minimumCount", 0)).expect(200);

        Map<String, Object> request = Map.of("definition", few, "asOf", DAY.toString());
        member.post("/api/v1/cohorts/members", request).expect(403);
        newUser(tenant, Role.VIEWER).post("/api/v1/cohorts/runs", Map.of("definition", few)).expect(403);
        JsonNode members = admin.post("/api/v1/cohorts/members", request).expect(200).json();
        assertThat(members.size()).isEqualTo(exact);
        assertThat(members.at("/0/properties/familyName").asString()).startsWith("Family");
        JsonNode log = tenant.api().get("/api/v1/access-log?limit=1").expect(200).json().get(0);
        assertThat(log.path("operation").asString()).isEqualTo("cohort members");
        assertThat(log.path("objectIds").size()).isEqualTo(exact);
    }

    @Test
    void a_run_is_recorded_and_respects_the_data_profile() {
        Map<String, Object> diabetes = REFERENCES.get("type 2 diabetes in ICD-10").definition();
        JsonNode entry;
        run(tenant.api(), diabetes);
        entry = tenant.api().get("/api/v1/access-log?limit=1").expect(200).json().get(0);
        assertThat(entry.path("operation").asString()).isEqualTo("cohort");
        assertThat(entry.path("detail").asString()).isEqualTo("condition E11, including more specific codes");
        assertThat(entry.path("objectTypes").valueStream().map(JsonNode::asString)).containsExactly("Condition", "Patient");
        assertThat(entry.path("resultCount").asInt()).isEqualTo(334);

        Api reception = user("Reception", Map.of("clinical", "HIDDEN"));
        assertThat(reception.post("/api/v1/cohorts/runs", Map.of("definition", diabetes)).expect(403).body()).contains("does not show the clinical data of Condition");
        assertThat(reception.post("/api/v1/cohorts/runs", Map.of("definition", definition(Map.of("kind", "VALUE", "metric", "hba1c")))).expect(403).body()).contains("hba1c");
        assertThat(run(reception, definition(Map.of("kind", "SEX", "values", List.of("female")))).path("patients").asInt()).isGreaterThan(100);

        Api ward = user("North", Map.of("types", Map.of("Patient", Map.of("rows", Map.of("path", List.of("managed_by"), "objects", List.of(north))),
                "Condition", Map.of("rows", Map.of("path", List.of("condition_of", "managed_by"), "objects", List.of(north))))));
        JsonNode own = run(ward, diabetes);
        assertThat(own.path("population").asInt()).isEqualTo(334);
        assertThat(own.path("patients").asLong()).isEqualTo(PEOPLE.stream().filter(p -> p.ward().equals("north") && p.has(c -> c.code().startsWith("E11"))).count());
        JsonNode masked = user("Study", Map.of("identifying", "PSEUDONYM")).post("/api/v1/cohorts/members", Map.of("definition", diabetes, "asOf", DAY.toString(), "limit", 3)).expect(200).json();
        assertThat(masked.size()).isEqualTo(3);
        assertThat(masked.toString()).doesNotContain("Family", "MRN-");
    }

    private Api user(String profile, Map<String, ?> rules) {
        String id = tenant.api().post("/api/v1/data-profiles", Map.of("name", profile, "rules", rules)).expect(201).json().path("id").asString();
        Api user = newUser(tenant, Role.ADMIN);
        tenant.api().put("/api/v1/users/" + user.get("/api/v1/me").json().at("/user/id").asString() + "/data-profile", Map.of("profileId", id)).expect(204);
        return user;
    }

    @Test
    void values_in_different_units_are_not_compared() {
        TestTenant other = newTenant();
        other.api().post("/api/v1/templates/fhir/install", null).expect(200);
        other.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        other.api().post("/api/v1/metrics", Map.of("apiName", "hba1c", "displayName", "HbA1c", "objectType", "Patient", "sensitivity", "CLINICAL")).expect(201);
        other.api().post("/api/v1/objects/batch", Map.of("items", IntStream.range(0, 2).mapToObj(i -> Map.of("objectType", "Patient", "externalId", "p" + i, "properties", Map.of("sex", "male"))).toList())).expect(200);
        other.api().post("/api/v1/observations/batch", Map.of("items", List.of(Map.of("objectType", "Patient", "externalId", "p0", "metric", "hba1c", "end", "2025-06-01", "value", 6.1, "unit", "%"),
                Map.of("objectType", "Patient", "externalId", "p1", "metric", "hba1c", "end", "2025-06-01", "value", 43, "unit", "mmol/mol")))).expect(200);
        Map<String, Object> above = Map.of("kind", "VALUE", "metric", "hba1c", "operator", "GREATER_THAN", "value", 7);
        assertThat(other.api().post("/api/v1/cohorts/runs", Map.of("definition", definition(above))).expect(422).body()).contains("different units: %, mmol/mol");
        Map<String, Object> percent = new HashMap<>(above);
        percent.put("unit", "%");
        assertThat(run(other.api(), definition(percent)).path("patients").asInt()).isZero();
        percent.put("value", 6);
        assertThat(run(other.api(), definition(percent)).path("patients").asInt()).isEqualTo(1);
    }

    @Test
    void a_definition_is_checked() {
        for (Map<String, Object> wrong : Arrays.<Map<String, Object>>asList(Map.of("kind", "CONDITION"), Map.of("kind", "CONDITION", "codes", List.of("E11%")), Map.of("kind", "AGE"), Map.of("kind", "AGE", "from", 5, "to", 4),
                Map.of("kind", "SEX"), Map.of("kind", "VALUE", "metric", "hba1c", "operator", "CONTAINS", "value", 1), Map.of("kind", "VALUE", "metric", "none"), Map.of("codes", List.of("E11")))) {
            tenant.api().post("/api/v1/cohorts/runs", Map.of("definition", definition(wrong))).expect(422);
        }
        tenant.api().post("/api/v1/cohorts/runs", Map.of("definition", Map.of("criteria", List.of()))).expect(422);
        tenant.api().post("/api/v1/cohorts/runs", Map.of()).expect(422);
        assertThat(newTenant().api().post("/api/v1/cohorts/runs", Map.of("definition", definition(Map.of("kind", "SEX", "values", List.of("male"))))).expect(422).body()).contains("Install the template fhir");
    }
}
