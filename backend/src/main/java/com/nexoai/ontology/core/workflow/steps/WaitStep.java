package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.workflow.WorkflowStep;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Pauses the run for {@code seconds}, at most 30 days. No thread waits meanwhile, and a restart does not matter. */
@Component
public class WaitStep implements WorkflowStep {

    public static final String TYPE = "WAIT";
    private static final long MAX_SECONDS = 30L * 24 * 3600;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void check(ObjectNode step) {
        if (!step.path("seconds").asString("").contains("${")) seconds(step);
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        return JsonNodeFactory.instance.objectNode().put("seconds", seconds(step));
    }

    private static long seconds(ObjectNode step) {
        long seconds = step.has("durationMs") ? Math.ceilDiv(step.path("durationMs").asLong(-1), 1000) : step.path("seconds").asLong(-1);
        if (seconds < 0 || seconds > MAX_SECONDS) throw WorkflowStep.invalid(step, "seconds has to be between 0 and " + MAX_SECONDS);
        return seconds;
    }
}
