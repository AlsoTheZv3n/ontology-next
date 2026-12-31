package com.nexoai.ontology.core.ml;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Finds the objects whose text is closest in meaning to a query. */
@Service
@RequiredArgsConstructor
public class SemanticSearchService {

    public static final int MAX_RESULTS = 100;

    /** @param similarity cosine similarity, 1 for the same direction */
    public record Hit(OntologyObject object, double similarity) {}

    private record Scored(UUID id, double similarity) {}

    private final EmbeddingService embeddings;
    private final SchemaCatalog schema;
    private final ObjectStore objects;
    private final JdbcTemplate jdbc;

    /** @param rows see {@link com.nexoai.ontology.core.object.ObjectQueryService} */
    @Transactional(readOnly = true)
    public List<Hit> search(String query, String objectType, int limit, double minSimilarity, String rows) {
        UUID typeId = schema.type(objectType).id();
        String vector = EmbeddingJob.vector(embeddings.embed(query));
        // The index returns neighbours of all tenants and types; continue until enough of them pass the filters
        jdbc.query("SELECT set_config('hnsw.iterative_scan', 'strict_order', true)", rs -> { });
        List<Scored> scored = jdbc.query("""
                SELECT o.id, 1 - (o.embedding <=> ?::vector) AS similarity FROM ontology_objects o
                 WHERE o.object_type_id = ? AND o.deleted_at IS NULL AND o.embedding IS NOT NULL AND o.embedding_model = ?
                """ + rows + " ORDER BY o.embedding <=> ?::vector LIMIT ?", (rs, i) -> new Scored(rs.getObject("id", UUID.class), rs.getDouble("similarity")),
                vector, typeId, embeddings.getModelName(), vector, Math.clamp(limit, 1, MAX_RESULTS));
        Map<UUID, OntologyObject> found = objects.byIds(scored.stream().map(Scored::id).toList());
        List<Hit> hits = new ArrayList<>();
        for (Scored s : scored) {
            OntologyObject object = found.get(s.id());
            if (object != null && s.similarity() >= minSimilarity) hits.add(new Hit(object, s.similarity()));
        }
        return hits;
    }
}
