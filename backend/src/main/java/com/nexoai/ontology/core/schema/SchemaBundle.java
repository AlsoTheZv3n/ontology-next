package com.nexoai.ontology.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexoai.ontology.core.domain.Cardinality;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.PropertyTypeCommand;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.RegisterObjectTypeCommand;
import com.nexoai.ontology.core.observation.Metric;

import java.util.List;
import java.util.Map;

/**
 * Object types, link types and metrics as a document: for exports, templates and code generators.
 *
 * @param matchRules by name of the object type
 * @param lifecycles by name of the object type
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SchemaBundle(List<RegisterObjectTypeCommand> objectTypes, List<Link> linkTypes, Map<String, MatchRules> matchRules,
                           List<Metric> metrics, Map<String, Lifecycle> lifecycles) {

    /** @param sourceType name of the object type at the beginning of the link */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Link(String apiName, String displayName, String sourceType, String targetType, Cardinality cardinality, String description,
                       List<PropertyTypeCommand> properties) {}

    public SchemaBundle {
        objectTypes = objectTypes == null ? List.of() : objectTypes;
        linkTypes = linkTypes == null ? List.of() : linkTypes;
        matchRules = matchRules == null ? Map.of() : matchRules;
        metrics = metrics == null ? List.of() : metrics;
        lifecycles = lifecycles == null ? Map.of() : lifecycles;
    }
}
