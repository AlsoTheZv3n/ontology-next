package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.action.ActionEngine;
import com.nexoai.ontology.core.action.ActionRecord;
import com.nexoai.ontology.core.action.ActionResult;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

/**
 * Executes an action: {@code {"type": "EXECUTE_ACTION", "actionType": "close", "objectId": "${trigger.id}",
 * "params": {"reason": "…"}}}. Without {@code objectId} it is the object of the trigger. An action that needs
 * approval waits for it; the run goes on.
 */
@Component
@RequiredArgsConstructor
class ExecuteActionStep implements WorkflowStep {

    private final ActionEngine actions;
    private final ObjectMapper mapper;

    @Override
    public String type() {
        return "EXECUTE_ACTION";
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "actionType");
        if (step.has("params") && !step.path("params").isObject()) throw WorkflowStep.invalid(step, "params has to be a JSON object");
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        String id = step.path("objectId").asString(context.document().path("trigger").path("id").asString(""));
        UUID objectId;
        try {
            objectId = id.isBlank() ? null : UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new Failure("'" + id + "' is not the id of an object");
        }
        JsonNode params = step.has("params") ? step.get("params") : JsonNodeFactory.instance.objectNode();
        ActionResult result = actions.execute(step.path("actionType").asString(""), objectId, params);
        if (result.status() == ActionRecord.Status.FAILED) throw new Failure(result.message(), mapper.valueToTree(result));
        return mapper.valueToTree(result);
    }
}
