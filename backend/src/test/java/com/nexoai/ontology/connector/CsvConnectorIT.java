package com.nexoai.ontology.connector;

import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CsvConnectorIT extends ConnectorTest {

    @Autowired
    FileStorage files;

    private String upload(byte[] content) {
        return tenant.api().upload("/api/v1/files", "C:\\Daten\\kunden.csv", content).expect(201).json().path("id").asString();
    }

    private String upload(String content) {
        return upload(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void an_uploaded_file_becomes_objects() {
        w.type("Customer", "name:STRING", "city:STRING", "revenue:DECIMAL", "active:BOOLEAN", "since:DATE");
        String file = upload("\uFEFFNr;Name;Ort;Umsatz;Aktiv;Seit\r\n1;\"Müller; \"\"Söhne\"\"\nAG\";Zürich;1'234'567.80;ja;01.02.2020\r\n2;C:\\temp;;;nein;\r\n3;zu;viele;1;ja;01.01.2020;x\r\n");
        assertThat(tenant.api().get("/api/v1/files/" + file).expect(200).json().path("name").asString()).isEqualTo("kunden.csv");
        Map<String, Object> config = Map.of("fileId", file, "delimiter", ";", "idColumn", "Nr");
        assertThat(tenant.api().post("/api/v1/connectors/inspect", Map.of("connectorType", "CSV", "config", config)).expect(200).json().path("columns").size()).isEqualTo(6);
        String source = source("kunden", "CSV", "Customer", config, Map.of("columnMapping", Map.of("Name", "name", "Ort", "city",
                "Umsatz", Map.of("property", "revenue", "type", "NUMBER"), "Aktiv", Map.of("property", "active", "type", "BOOLEAN"),
                "Seit", Map.of("property", "since", "type", "DATE", "format", "dd.MM.yyyy"))));
        JsonNode run = sync(source);
        assertRun(run, "PARTIAL", 2, 0, 0, 0, 1);
        JsonNode first = w.search("Customer", "filter: {property: \"city\", operator: EQUALS, value: \"Zürich\"}").at("/items/0/properties");
        assertThat(first.path("name").asString()).isEqualTo("Müller; \"Söhne\"\nAG");
        assertThat(first.path("revenue").decimalValue()).isEqualByComparingTo("1234567.80");
        assertThat(first.path("since").asString()).isEqualTo("2020-02-01");
        JsonNode second = w.search("Customer", "filter: {property: \"active\", operator: EQUALS, value: false}").at("/items/0/properties");
        assertThat(second.path("name").asString()).isEqualTo("C:\\temp");
        assertThat(second.has("city")).isFalse();
        assertThat(tenant.api().get("/api/v1/connectors/" + source + "/rejected-records").json().at("/0/reasons/0/message").asString()).contains("7 values instead of 6");

        // The file stays while a source uses it
        tenant.api().delete("/api/v1/files/" + file).expect(409);
        String next = upload("Nr;Name;Ort;Umsatz;Aktiv;Seit\n1;Alpha;;;;\n");
        tenant.api().patch("/api/v1/connectors/" + source, Map.of("config", Map.of("fileId", next, "delimiter", ";", "idColumn", "Nr"))).expect(200);
        assertRun(sync(source), "SUCCESS", 0, 1, 0, 1, 0);
        TenantContext.runAs(tenant.id(), "test", files::deleteExpired);
        tenant.api().get("/api/v1/files/" + file).expect(404);
        tenant.api().get("/api/v1/files/" + next).expect(200);
    }

    @Test
    void encodings_paths_and_foreign_files() {
        w.type("Customer", "name:STRING");
        byte[] latin = "id,name\n1,Zürich\n".getBytes(Charset.forName("windows-1252"));
        String file = upload(latin);
        String wrong = source("a", "CSV", "Customer", Map.of("fileId", file, "idColumn", "id"), Map.of());
        assertThat(sync(wrong).path("error").asString()).contains("another encoding");
        tenant.api().patch("/api/v1/connectors/" + wrong, Map.of("config", Map.of("fileId", file, "idColumn", "id", "encoding", "windows-1252"))).expect(200);
        assertRun(sync(wrong), "SUCCESS", 1, 0, 0, 0, 0);
        for (Map<String, ?> config : List.<Map<String, ?>>of(Map.of("filePath", "/etc/passwd", "idColumn", "id"), Map.of("fileId", "/etc/passwd", "idColumn", "id"), Map.of("fileId", file))) {
            tenant.api().post("/api/v1/connectors", Map.of("apiName", "x", "connectorType", "CSV", "targetObjectType", "Customer", "config", config)).expect(422);
        }
        TestTenant other = newTenant();
        new com.nexoai.ontology.support.Workspace(other.api()).type("Customer", "name:STRING");
        other.api().post("/api/v1/connectors", Map.of("apiName", "x", "connectorType", "CSV", "targetObjectType", "Customer",
                "config", Map.of("fileId", file, "idColumn", "id"))).expect(404);
        other.api().get("/api/v1/files/" + file).expect(404);
        other.api().delete("/api/v1/files/" + file).expect(404);
    }

    @Test
    void a_large_file_is_read_in_portions() {
        w.type("Customer", "name:STRING");
        StringBuilder csv = new StringBuilder("id,name\n");
        for (int i = 0; i < 3_000; i++) csv.append(i).append(',').append("x".repeat(1_000)).append(i).append('\n');
        String source = source("big", "CSV", "Customer", Map.of("fileId", upload(csv.toString()), "idColumn", "id"), Map.of());
        assertRun(sync(source), "SUCCESS", 3_000, 0, 0, 0, 0);
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM stored_file_chunks WHERE tenant_id = ?", Integer.class, tenant.id())).isEqualTo(3);
    }
}
