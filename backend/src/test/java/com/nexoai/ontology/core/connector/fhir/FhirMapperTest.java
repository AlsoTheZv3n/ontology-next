package com.nexoai.ontology.core.connector.fhir;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FhirMapperTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final FhirMapper fhir = new FhirMapper("https://fhir.example.org/r4");

    private FhirMapper.Mapped map(String json) {
        return fhir.map((ObjectNode) mapper.readTree(json.replace('\'', '"')));
    }

    @Test
    void references_lead_to_resources_of_the_same_server() {
        String[] references = {"Patient/1", "https://fhir.example.org/r4/Patient/1", "Patient/1/_history/3"};
        for (String reference : references) {
            var links = map("{'resourceType': 'Condition', 'id': 'c', 'subject': {'reference': '" + reference + "'}}").items().getFirst().links();
            assertThat(links).as(reference).singleElement().satisfies(l -> assertThat(l.targetExternalId()).isEqualTo("Patient/1"));
        }
        for (String reference : new String[]{"https://other.example.org/Patient/1", "#p", "urn:uuid:1", "Patient?identifier=1", "Group/1"}) {
            assertThat(map("{'resourceType': 'Condition', 'id': 'c', 'subject': {'reference': '" + reference + "'}}").items().getFirst().links()).as(reference).isEmpty();
        }
    }

    @Test
    void numbers_become_values_and_everything_else_an_object() {
        String start = "{'resourceType': 'Observation', 'id': 'o', 'status': 'final', 'subject': {'reference': 'Patient/1'}, 'effectiveDateTime': '2025-01-02', 'code': {'coding': [{'system': 'http://loinc.org', 'code': '1-1'}]}, ";
        assertThat(map(start + "'valueQuantity': {'value': 5.10, 'code': 'mmol/L'}}").measurements()).singleElement()
                .satisfies(m -> assertThat(m.value() + " " + m.unit() + " " + m.at()).isEqualTo("5.1 mmol/L 2025-01-02T00:00:00Z"));
        var below = map(start + "'valueQuantity': {'value': 5, 'unit': 'mg', 'comparator': '<'}}");
        assertThat(below.measurements()).isEmpty();
        assertThat(below.items().getFirst().properties().path("value").toString()).isEqualTo("{\"value\":5,\"unit\":\"mg\",\"comparator\":\"<\"}");
        assertThat(map(start + "'valueString': 'positive'}").items().getFirst().properties().path("valueText").asString()).isEqualTo("positive");
        assertThat(map(start.replace("final", "entered-in-error") + "'valueQuantity': {'value': 5}}").items()).isEmpty();
    }

    @Test
    void incomplete_dates_are_left_out() {
        var born = map("{'resourceType': 'Patient', 'id': '1', 'birthDate': '1980', 'gender': 'x', 'deceasedDateTime': '2020-05'}").items().getFirst().properties();
        assertThat(born.toString()).isEqualTo("{\"birthYear\":1980}");
        assertThat(map("{'resourceType': 'Condition', 'id': '1', 'onsetDateTime': '2020-05', 'recordedDate': '2020-05-06T10:00:00Z'}").items().getFirst().properties().toString())
                .isEqualTo("{\"recordedDate\":\"2020-05-06\"}");
    }

    @Test
    void unusable_resources_say_why() {
        assertThatThrownBy(() -> map("{'resourceType': 'Patient'}")).hasMessage("The resource has no id");
        assertThatThrownBy(() -> map("{'resourceType': 'Device', 'id': '1'}")).hasMessageContaining("Device are not supported");
    }

    @Test
    void metric_names_are_valid_names() {
        var code = new FhirMapper.Coding("http://loinc.org", "4548-4", "HbA1c");
        assertThat(FhirWriter.metric(new FhirMapper.Measurement("Patient/1", code, null, null, null, null))).isEqualTo("loinc_4548_4");
        var own = new FhirMapper.Coding("urn:oid:2.16.756", "Hb/A1", null);
        assertThat(FhirWriter.metric(new FhirMapper.Measurement("Patient/1", own, null, null, null, null))).isEqualTo("m_2_16_756_hb_a1");
    }
}
