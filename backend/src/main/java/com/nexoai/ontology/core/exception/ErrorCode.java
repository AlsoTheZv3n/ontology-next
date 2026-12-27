package com.nexoai.ontology.core.exception;

/** Stable, machine-readable error codes with the HTTP status they map to. */
public enum ErrorCode {
    INVALID_REQUEST(400),
    UNAUTHENTICATED(401),
    FORBIDDEN(403),
    NOT_FOUND(404),
    CONFLICT(409),
    /** The lifecycle of the object type has no such way; the details name the ones it has. */
    INVALID_TRANSITION(409),
    VALIDATION_FAILED(422),
    LIMIT_EXCEEDED(402),
    RATE_LIMITED(429),
    INTERNAL(500),
    UPSTREAM_FAILED(502),
    UNAVAILABLE(503);

    private final int status;

    ErrorCode(int status) {
        this.status = status;
    }

    public int status() {
        return status;
    }
}
