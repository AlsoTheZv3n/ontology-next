package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Calls an address: {@code {"type": "WEBHOOK", "url": "https://…", "method": "POST", "headers": {…}, "body": {…}}}.
 * Without a body the trigger is sent. The output has {@code status} and {@code body}. A status other than 2xx
 * fails the step.
 */
@Component
@RequiredArgsConstructor
class WebhookStep implements WorkflowStep {

    private static final Set<String> METHODS = Set.of("POST", "PUT", "PATCH", "GET", "DELETE");
    private static final int MAX_BODY = 10_000;

    private final ObjectMapper mapper;
    private final OutboundHttp http;

    @Override
    public String type() {
        return "WEBHOOK";
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "url");
        if (!METHODS.contains(method(step))) throw WorkflowStep.invalid(step, "method has to be one of " + METHODS);
        if (step.has("headers") && !step.path("headers").isObject()) throw WorkflowStep.invalid(step, "headers has to be a JSON object");
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        Map<String, String> headers = new HashMap<>();
        step.path("headers").properties().forEach(h -> headers.put(h.getKey(), h.getValue().asString("")));
        // The same for every attempt, so that a receiver can recognise a repetition
        headers.putIfAbsent("Idempotency-Key", context.runId() + "/" + step.path("name").asString(""));
        String method = method(step);
        String body = method.equals("GET") ? null : (step.has("body") ? step.get("body") : context.document().path("trigger")).toString();
        OutboundHttp.Response response = http.send(method, step.path("url").asString(""), headers, body,
                Duration.ofSeconds(step.path("timeoutSeconds").asInt(30)), OutboundHttp.DEFAULT_MAX_BYTES);
        ObjectNode output = JsonNodeFactory.instance.objectNode().put("status", response.status());
        output.set("body", body(response.body()));
        if (!response.ok()) throw new Failure("HTTP " + response.status(), output);
        return output;
    }

    private JsonNode body(String text) {
        if (text.length() <= MAX_BODY) {
            try {
                return mapper.readTree(text);
            } catch (JacksonException e) {
                // no JSON
            }
        }
        return JsonNodeFactory.instance.stringNode(text.length() > MAX_BODY ? text.substring(0, MAX_BODY) + "…" : text);
    }

    private static String method(ObjectNode step) {
        return step.path("method").asString("POST").toUpperCase();
    }
}
