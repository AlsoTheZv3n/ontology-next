package com.nexoai.ontology.core.action;

import java.util.UUID;

/** @param recordId entry of the action log */
public record ActionResult(ActionRecord.Status status, UUID objectId, String message, UUID recordId) {

    public boolean success() {
        return status == ActionRecord.Status.EXECUTED;
    }
}
