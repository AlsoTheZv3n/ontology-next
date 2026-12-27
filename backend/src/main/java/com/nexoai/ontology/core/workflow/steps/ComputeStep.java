package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Calculates a value for later steps: {@code {"type": "COMPUTE", "name": "total", "expression": "…"}}. */
@Component
class ComputeStep implements WorkflowStep {

    @Override
    public String type() {
        return "COMPUTE";
    }

    @Override
    public Set<String> formulas() {
        return Set.of("expression");
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "expression");
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        return Expression.parse(step.path("expression").asString("")).evaluate(context.document());
    }
}
