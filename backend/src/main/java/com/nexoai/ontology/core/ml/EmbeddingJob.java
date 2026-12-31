package com.nexoai.ontology.core.ml;

import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Computes the embeddings that are missing, outdated or from another model, for one object type.
 * Payload: {@code {"objectTypeId": …}}. Enqueued after every change of text; one waiting job per type
 * covers any number of changes.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class EmbeddingJob implements JobHandler {

    private static final int BATCH = 64;

    private record Pending(UUID id, long version, JsonNode properties) {}

    private final EmbeddingService embeddings;
    private final SystemWork systemWork;
    private final SchemaCatalog schema;
    private final JobQueue jobs;
    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Override
    public String type() {
        return ObjectWriter.EMBED_JOB;
    }

    @Override
    public void handle(JsonNode payload) {
        UUID typeId = UUID.fromString(payload.path("objectTypeId").asString());
        FieldVault.Sealer sealer = vault.sealer(typeId);
        int total = 0;
        List<Pending> batch;
        while (!(batch = nextBatch(typeId)).isEmpty()) {
            jdbc.batchUpdate("""
                    UPDATE ontology_objects SET embedding = ?::vector, embedding_model = ?, embedded_at = now()
                     WHERE id = ? AND version = ?
                    """, batch.stream().sorted(Comparator.comparing(o -> o.id().toString())).map(o -> new Object[]{vector(embeddings.embedObject(o.properties(), sealer::covers)),
                    embeddings.getModelName(), o.id(), o.version()}).toList());
            total += batch.size();
        }
        if (total > 0) log.info("Embedded {} objects of type {}", total, typeId);
    }

    private List<Pending> nextBatch(UUID typeId) {
        return jdbc.query("""
                SELECT id, version, properties FROM ontology_objects
                 WHERE object_type_id = ? AND deleted_at IS NULL
                   AND (embedded_at IS NULL OR embedding_model IS DISTINCT FROM ?) LIMIT ?
                """, (rs, i) -> new Pending(rs.getObject("id", UUID.class), rs.getLong("version"),
                mapper.readTree(rs.getString("properties"))), typeId, embeddings.getModelName(), BATCH);
    }

    /** Covers objects from before a change of the model. */
    @EventListener(ApplicationReadyEvent.class)
    public void enqueueStale() {
        for (SystemWork.Item type : systemWork.staleEmbeddings(embeddings.getModelName())) {
            TenantContext.runAs(type.tenantId(), "system:embed", () -> enqueue(type.id()));
        }
    }

    /** Computes all embeddings of the current tenant anew. Returns the number of object types. */
    public int rebuildAll() {
        jdbc.update("UPDATE ontology_objects SET embedded_at = NULL WHERE deleted_at IS NULL");
        var types = schema.types();
        types.forEach(type -> enqueue(type.id()));
        return types.size();
    }

    private void enqueue(UUID typeId) {
        jobs.enqueueOnce(type(), typeId.toString(), Map.of("objectTypeId", typeId));
    }

    static String vector(float[] values) {
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) text.append(i == 0 ? "" : ",").append(values[i]);
        return text.append(']').toString();
    }
}
