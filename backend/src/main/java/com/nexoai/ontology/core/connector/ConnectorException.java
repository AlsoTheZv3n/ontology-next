package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

/** A source cannot be read. The message is shown to the user, so it must not contain secrets. */
public class ConnectorException extends OntologyException {

    public ConnectorException(String message) {
        super(ErrorCode.UPSTREAM_FAILED, message);
    }

    public ConnectorException(String message, Throwable cause) {
        super(ErrorCode.UPSTREAM_FAILED, message, cause);
    }
}
