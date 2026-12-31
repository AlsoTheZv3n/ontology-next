package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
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
        Set<String> toReview = new TreeSet<>();
        for (UUID id : ids) {
            // Read one by one: a merge changes the next ones
            OntologyObject object = objects.byIds(List.of(id)).get(id);
            if (object == null) continue;
            for (var candidate : engine.findDuplicates(object, MAX_CANDIDATES_PER_OBJECT)) {
                if (candidate.merge() && decisions.merge(object, candidate)) break;   // the object that remains is looked at again
                if (decisions.propose(object, candidate)) toReview.add(object.getObjectTypeName());
            }
        }
        toReview.forEach(decisions::announce);
    }
}
