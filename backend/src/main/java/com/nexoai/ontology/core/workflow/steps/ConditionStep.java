package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Chooses a branch: {@code {"type": "CONDITION", "expression": "trigger.object.properties.revenue > 10000",
 * "then": […], "else": […]}}. Without branches, a false condition ends the run.
 */
@Component
class ConditionStep implements WorkflowStep {

    @Override
    public String type() {
        return "CONDITION";
    }

    @Override
    public Set<String> formulas() {
        return Set.of("expression");
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "expression");
        for (String branch : new String[]{"then", "else"}) {
            if (step.has(branch) && !step.path(branch).isArray()) throw WorkflowStep.invalid(step, branch + " has to be a list of steps");
        }
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        boolean matched = Expression.parse(step.path("expression").asString("")).test(context.document());
        return JsonNodeFactory.instance.objectNode().put("matched", matched);
    }
}
