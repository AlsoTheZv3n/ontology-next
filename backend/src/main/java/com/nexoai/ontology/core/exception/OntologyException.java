package com.nexoai.ontology.core.exception;

import java.util.List;

/** An expected failure. The message is meant for the caller and is returned to it. */
public class OntologyException extends RuntimeException {

    private final ErrorCode code;
    private final transient List<?> details;

    public OntologyException(String message) {
        this(ErrorCode.INVALID_REQUEST, message);
    }

    public OntologyException(ErrorCode code, String message) {
        this(code, message, List.of(), null);
    }

    public OntologyException(ErrorCode code, String message, Throwable cause) {
        this(code, message, List.of(), cause);
    }

    public OntologyException(ErrorCode code, String message, List<?> details, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.details = details;
    }

    public ErrorCode code() {
        return code;
    }

    /** Structured details, for example one entry per invalid field. */
    public List<?> details() {
        return details == null ? List.of() : details;
    }

    public static OntologyException notFound(String what, Object id) {
        return new OntologyException(ErrorCode.NOT_FOUND, what + " not found: " + id);
    }
}
