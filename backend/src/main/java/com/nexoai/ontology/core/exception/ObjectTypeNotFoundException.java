package com.nexoai.ontology.core.exception;

import java.util.UUID;

public class ObjectTypeNotFoundException extends OntologyException {
    public ObjectTypeNotFoundException(UUID id) {
        super(ErrorCode.NOT_FOUND, "ObjectType not found: " + id);
    }
}
