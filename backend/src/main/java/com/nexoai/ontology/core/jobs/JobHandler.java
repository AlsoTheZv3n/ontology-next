package com.nexoai.ontology.core.jobs;

import tools.jackson.databind.JsonNode;

import java.time.Duration;

/**
 * Executes the jobs of one type, inside the tenant that enqueued them. A job can run more than once
 * (after an error or a crash), so handlers have to tolerate repetition.
 */
public interface JobHandler {

    String type();

    void handle(JsonNode payload) throws Exception;

    /** Attempts before the job is set aside as DEAD. */
    default int maxAttempts() {
        return 8;
    }

    /** Called once when the last attempt failed. */
    default void givenUp(JsonNode payload, String error) {}

    default Duration backoff(int attempt) {
        return Duration.ofSeconds(Math.min(3600, 5L << Math.min(attempt, 10)));
    }
}
