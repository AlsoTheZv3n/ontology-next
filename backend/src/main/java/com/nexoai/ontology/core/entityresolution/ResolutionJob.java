package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

/** Looks for duplicates of objects that were created or changed. Payload: {@code {"ids": […]}}. */
@Component
@RequiredArgsConstructor
class ResolutionJob implements JobHandler {

    private static final int MAX_CANDIDATES_PER_OBJECT = 5;

    private final ObjectStore objects;
    private final EntityResolutionEngine engine;
    private final ResolutionService decisions;

    @Override
    public String type() {
        return ObjectWriter.RESOLVE_JOB;
    }

    @Override
    public void handle(JsonNode payload) {
        List<UUID> ids = payload.path("ids").valueStream().map(id -> UUID.fromString(id.asString())).toList();
        for (OntologyObject object : objects.byIds(ids).values()) {
            for (var candidate : engine.findDuplicates(object, MAX_CANDIDATES_PER_OBJECT)) {
                decisions.propose(object, candidate);
            }
        }
    }
}
