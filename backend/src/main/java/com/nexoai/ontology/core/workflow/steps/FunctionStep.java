package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.functions.FunctionService;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Calls a function of the workspace: {@code {"type": "FUNCTION", "name": "score", "function": "risk", "input": {"amount": "${…}"}}}. */
@Component
@RequiredArgsConstructor
class FunctionStep implements WorkflowStep {

    private final FunctionService functions;

    @Override
    public String type() {
        return "FUNCTION";
    }

    @Override
    public void check(ObjectNode step) {
        functions.requireCallable(WorkflowStep.required(step, "function"), input(step));
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        return functions.call(step.path("function").asString(""), input(step), context.runId());
    }

    private static JsonNode input(ObjectNode step) {
        return step.has("input") ? step.get("input") : JsonNodeFactory.instance.objectNode();
    }
}
