package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.workflow.WorkflowStep;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Keeps a text in the results of the run. It can contain data of objects, so it does not go to the server's log. */
@Component
class LogStep implements WorkflowStep {

    @Override
    public String type() {
        return "LOG";
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "message");
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        JsonNode message = step.path("message");
        return JsonNodeFactory.instance.objectNode().put("message", message.isValueNode() ? message.asString("") : message.toString());
    }
}
