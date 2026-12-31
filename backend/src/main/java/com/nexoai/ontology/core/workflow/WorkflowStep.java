package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.UUID;

/**
 * One kind of step. Formulas in {@code ${…}} are replaced before {@link #execute} is called, except in the
 * fields that {@link #formulas} names: these contain a formula as a whole and are given as text.
 */
public interface WorkflowStep {

    /** @param document {@code trigger} and the outputs of earlier steps, as formulas see them */
    record Context(UUID runId, String workflow, JsonNode document) {}

    /** The step did not succeed. It is repeated if its definition says so. */
    class Failure extends RuntimeException {
        private final transient JsonNode output;

        public Failure(String message) {
            this(message, null);
        }

        public Failure(String message, JsonNode output) {
            super(message);
            this.output = output;
        }

        public JsonNode output() {
            return output;
        }
    }

    String type();

    /** Fields that are a formula. */
    default Set<String> formulas() {
        return Set.of();
    }

    /** Checks the definition when the workflow is saved. Values can still contain formulas. */
    void check(ObjectNode step);

    /** Returns the output, which later steps can use. Any exception fails the step. */
    JsonNode execute(ObjectNode step, Context context) throws Exception;

    static String required(ObjectNode step, String field) {
        String value = step.path(field).asString("").trim();
        if (value.isEmpty()) throw invalid(step, field + " is required");
        return value;
    }

    static OntologyException invalid(ObjectNode step, String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, "Step " + step.path("name").asString("?") + ": " + message);
    }
}
