package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.workflow.WorkflowContext;
import com.nexoai.ontology.core.workflow.WorkflowStepExecutor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Sends the workflow context, or a configured body, to a URL. A status other than 2xx fails the step.
 *
 * <pre>
 * { "type": "WEBHOOK", "url": "https://…", "method": "POST", "body": {…},
 *   "headers": {"X-Auth": "…"}, "timeoutSeconds": 10 }
 * </pre>
 */
@Component
@RequiredArgsConstructor
public class WebhookStep implements WorkflowStepExecutor {

    private static final int MAX_OUTPUT = 1024;
    private static final int MAX_TIMEOUT_SECONDS = 30;
    private static final Set<String> METHODS = Set.of("POST", "PUT", "PATCH", "GET", "DELETE");

    private final ObjectMapper mapper;
    private final OutboundHttp http;

    @Override
    public String stepType() {
        return "WEBHOOK";
    }

    @Override
    public StepResult execute(JsonNode config, WorkflowContext context) {
        String url = config.path("url").asString("");
        String method = config.path("method").asString("POST").toUpperCase();
        if (url.isBlank()) return StepResult.fail("missing url");
        if (!METHODS.contains(method)) return StepResult.fail("unsupported method " + method);
        Map<String, String> headers = new HashMap<>();
        config.path("headers").properties().forEach(h -> headers.put(h.getKey(), h.getValue().asString("")));
        JsonNode body = config.has("body") ? config.get("body") : context.root();
        Duration timeout = Duration.ofSeconds(Math.clamp(config.path("timeoutSeconds").asLong(10), 1, MAX_TIMEOUT_SECONDS));
        try {
            OutboundHttp.Response response = http.send(method, url, headers, method.equals("GET") ? null : body.toString(),
                    timeout, OutboundHttp.DEFAULT_MAX_BYTES);
            ObjectNode output = mapper.createObjectNode();
            output.put("status", response.status());
            output.put("body", response.body().length() > MAX_OUTPUT ? response.body().substring(0, MAX_OUTPUT) + "…" : response.body());
            return response.ok() ? StepResult.ok(output) : new StepResult("FAILED", output, "HTTP " + response.status());
        } catch (OntologyException e) {
            return StepResult.fail(e.getMessage());
        }
    }
}
