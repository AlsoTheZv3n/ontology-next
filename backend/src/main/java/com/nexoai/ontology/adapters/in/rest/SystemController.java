package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.ml.EmbeddingJob;
import com.nexoai.ontology.core.ml.EmbeddingService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Background work of the workspace: failed jobs and embeddings. */
@RestController
@RequiredArgsConstructor
public class SystemController {

    private final JobQueue jobs;
    private final EmbeddingJob embeddingJob;
    private final EmbeddingService embeddings;

    public record EmbeddingModel(String model, int dimension, boolean semantic) {}

    @GetMapping("/api/v1/embeddings/model")
    @PreAuthorize("hasAuthority('schema:read')")
    public EmbeddingModel model() {
        return new EmbeddingModel(embeddings.getModelName(), EmbeddingService.EMBEDDING_DIMENSION,
                embeddings.isRealModelAvailable());
    }

    @PostMapping("/api/v1/embeddings/rebuild")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Integer> rebuild() {
        return Map.of("objectTypes", embeddingJob.rebuildAll());
    }

    @GetMapping("/api/v1/jobs/dead")
    @PreAuthorize("hasAuthority('workflows:manage')")
    public List<Map<String, Object>> dead(@RequestParam(defaultValue = "50") int limit) {
        return jobs.dead(Math.clamp(limit, 1, 200));
    }

    @PostMapping("/api/v1/jobs/{id}/retry")
    @PreAuthorize("hasAuthority('workflows:manage')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void retry(@PathVariable UUID id) {
        if (!jobs.retry(id)) throw OntologyException.notFound("Failed job", id);
    }

    @DeleteMapping("/api/v1/jobs/{id}")
    @PreAuthorize("hasAuthority('workflows:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@PathVariable UUID id) {
        if (!jobs.discard(id)) throw OntologyException.notFound("Failed job", id);
    }
}
