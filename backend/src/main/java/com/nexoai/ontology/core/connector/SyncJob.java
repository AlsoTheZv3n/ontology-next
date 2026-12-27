package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SyncJob {

    private final ConnectorRegistry connectorRegistry;
    private final RecordMapper recordMapper;
    private final SchemaCatalog schema;
    private final ObjectWriter writer;

    public SyncResult sync(UUID dataSourceId, ConnectorType connectorType, JsonNode rawConfig,
                           Map<String, String> columnMapping, UUID objectTypeId) {
        Instant startedAt = Instant.now();
        ConnectorConfig config = ConnectorConfig.builder().dataSourceId(dataSourceId).type(connectorType)
                .rawConfig(rawConfig).columnMapping(columnMapping).targetObjectTypeId(objectTypeId).build();
        try {
            List<SourceRecord> records = connectorRegistry.getConnector(connectorType).fetchRecords(config).stream()
                    .map(r -> new SourceRecord(r.externalId(),
                            recordMapper.toOntologyObject(r, columnMapping, objectTypeId).getProperties())).toList();
            var result = writer.upsertAll(schema.type(objectTypeId), dataSourceId, records, UUID.randomUUID(), true,
                    ChangeSource.connector(dataSourceId, connectorType.name()));
            return SyncResult.success(result.created(), result.updated(), result.rejected().size(), startedAt);
        } catch (ConnectorException e) {
            return SyncResult.failed(e.getMessage(), startedAt);
        }
    }
}
