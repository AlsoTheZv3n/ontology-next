package com.nexoai.ontology.core.action;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/** One requested or executed action. */
public record ActionRecord(UUID id, UUID actionTypeId, String actionType, UUID objectId, Status status,
                           String performedBy, Instant performedAt, JsonNode params, JsonNode beforeState,
                           JsonNode afterState, Long objectVersion, UUID sessionId, String reasoning,
                           String decidedBy, Instant decidedAt, String decisionComment, String errorMessage) {

    public enum Status { PENDING_APPROVAL, APPROVED, EXECUTED, FAILED, REJECTED }
}
