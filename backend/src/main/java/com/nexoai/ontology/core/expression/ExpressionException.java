package com.nexoai.ontology.core.expression;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

/** A formula is wrong or cannot be evaluated for a document. */
public class ExpressionException extends OntologyException {

    public ExpressionException(String message) {
        super(ErrorCode.VALIDATION_FAILED, message);
    }
}
