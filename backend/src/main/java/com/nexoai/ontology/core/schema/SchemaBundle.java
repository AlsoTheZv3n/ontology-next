package com.nexoai.ontology.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexoai.ontology.core.domain.Cardinality;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.RegisterObjectTypeCommand;

import java.util.List;

/** Object types and link types as a document: for exports, templates and code generators. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SchemaBundle(List<RegisterObjectTypeCommand> objectTypes, List<Link> linkTypes) {

    /** @param sourceType name of the object type at the beginning of the link */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Link(String apiName, String displayName, String sourceType, String targetType, Cardinality cardinality, String description) {}

    public SchemaBundle {
        objectTypes = objectTypes == null ? List.of() : objectTypes;
        linkTypes = linkTypes == null ? List.of() : linkTypes;
    }
}
