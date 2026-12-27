package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.MatchRuleService;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Applies the match rules of a type to the objects that exist, after the rules changed. */
@Component
@RequiredArgsConstructor
class MatchRuleJob implements JobHandler {

    private final SchemaCatalog schema;
    private final ObjectWriter writer;
    private final ResolutionService decisions;

    @Override
    public String type() {
        return MatchRuleService.APPLY_JOB;
    }

    @Override
    public void handle(JsonNode payload) {
        TypeDefinition type = schema.type(UUID.fromString(payload.path("objectTypeId").asString()));
        writer.refreshBlockingKeys(type);
        decisions.scan(type.name());
    }
}
