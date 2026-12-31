package com.nexoai.ontology.core.workflow;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One execution of a workflow.
 *
 * @param trigger  what started it, for formulas
 * @param position index of the next step in the compiled {@link Program}
 * @param attempt  how often the next step has failed already
 * @param resumeAt when a waiting run continues
 */
public record WorkflowRun(UUID id, UUID workflowId, Status status, JsonNode trigger, List<StepResult> results, String error,
                          String createdBy, Instant createdAt, Instant startedAt, Instant finishedAt, Instant resumeAt,
                          @JsonIgnore ArrayNode steps, @JsonIgnore int position, @JsonIgnore int attempt, @JsonIgnore int depth) {

    /** WAITING: for the end of a WAIT step or for the next attempt of a failed one. */
    public enum Status { QUEUED, RUNNING, WAITING, COMPLETED, FAILED, CANCELLED }

    /** @param status OK or FAILED */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepResult(String step, String type, String status, JsonNode output, String error, int attempts,
                             long durationMs, Instant finishedAt) {}
}
