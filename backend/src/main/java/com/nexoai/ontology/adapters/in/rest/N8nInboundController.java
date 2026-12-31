package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.Rejection;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.object.ObjectWriter.UpsertResult;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Entry points for n8n workflows, called with an API key that has the scope {@code objects:write}.
 * A record is a flat JSON object; its {@code externalId}, if present, identifies the object.
 */
@RestController
@RequestMapping("/api/v1/inbound/n8n")
@RequiredArgsConstructor
public class N8nInboundController {

    private static final ChangeSource SOURCE = ChangeSource.system("n8n");
    private static final int MAX_RECORDS = 1_000;

    private final ObjectWriter writer;
    private final ObjectReader reader;
    private final SchemaCatalog schema;

    public record WrittenObject(UUID id, long version) {}

    public record BulkResult(int created, int updated, int unchanged, List<Rejection> failed) {}

    @PostMapping("/objects/{objectType}")
    @PreAuthorize("hasAuthority('objects:write')")
    public ResponseEntity<WrittenObject> write(@PathVariable String objectType, @RequestBody ObjectNode record) {
        String externalId = externalId(record);
        if (externalId == null) reader.requireWrite(objectType, null, record);
        else reader.requireBulkWrite(Map.of(objectType, Set.copyOf(record.propertyNames())));
        OntologyObject object = externalId == null ? writer.create(objectType, record, SOURCE)
                : writer.upsert(objectType, null, new SourceRecord(externalId, record), SOURCE);
        return ResponseEntity.status(object.getVersion() == 1 ? HttpStatus.CREATED : HttpStatus.OK)
                .body(new WrittenObject(object.getId(), object.getVersion()));
    }

    /** The result of a workflow that an action started. */
    @PostMapping("/callback/{objectId}")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void callback(@PathVariable UUID objectId, @RequestBody ObjectNode properties) {
        reader.requireWrite(null, objectId, properties);
        writer.update(objectId, properties, null, SOURCE);
    }

    /** Every record needs an {@code externalId}. Those that do not fit are reported; the others are written. */
    @PostMapping("/bulk/{objectType}")
    @PreAuthorize("hasAuthority('objects:write')")
    public BulkResult bulk(@PathVariable String objectType, @RequestBody List<ObjectNode> records) {
        if (records.size() > MAX_RECORDS) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "At most " + MAX_RECORDS + " records per request");
        }
        reader.requireBulkWrite(Map.of(objectType, records.stream().flatMap(r -> r.propertyNames().stream()).filter(p -> !p.equals("externalId")).collect(Collectors.toSet())));
        UpsertResult result = writer.upsertAll(schema.type(objectType), null,
                records.stream().map(r -> new SourceRecord(externalId(r), r)).toList(), null, false, SOURCE);
        return new BulkResult(result.created(), result.updated(), result.unchanged(), result.rejected());
    }

    private static String externalId(ObjectNode record) {
        var id = record.remove("externalId");
        return id == null || id.isNull() ? null : id.asString();
    }
}
