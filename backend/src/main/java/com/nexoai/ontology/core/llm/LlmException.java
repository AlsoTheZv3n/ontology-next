package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

import java.util.List;

/** The model gave no usable answer. */
public class LlmException extends OntologyException {

    public enum Kind {
        /** Missing or wrong key, unknown model: somebody has to change the configuration. */
        CONFIGURATION,
        RATE_LIMITED,
        UNREACHABLE,
        /** The provider refused the request or answered with something unexpected. */
        BAD_ANSWER
    }

    private final Kind kind;

    public LlmException(Kind kind, String message, Throwable cause) {
        super(kind == Kind.CONFIGURATION || kind == Kind.UNREACHABLE ? ErrorCode.UNAVAILABLE : ErrorCode.UPSTREAM_FAILED,
                message, List.of(), cause);
        this.kind = kind;
    }

    public LlmException(Kind kind, String message) {
        this(kind, message, null);
    }

    public Kind kind() {
        return kind;
    }
}
