package com.nexoai.ontology.core.workflow.steps;

import com.nexoai.ontology.core.notification.Channel;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.workflow.WorkflowStep;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Informs people of the workspace, on the channels they chose:
 * {@code {"type": "NOTIFY", "recipients": ["ann@example.com"], "title": "…", "body": "…"}},
 * or a room: {@code {"type": "NOTIFY", "channel": "SLACK", "webhookUrl": "https://…", "title": "…"}}.
 */
@Component
@RequiredArgsConstructor
class NotifyStep implements WorkflowStep {

    private final NotificationService notifications;

    @Override
    public String type() {
        return "NOTIFY";
    }

    @Override
    public void check(ObjectNode step) {
        WorkflowStep.required(step, "title");
        if (step.has("channel")) {
            if (!Set.of("SLACK", "TEAMS").contains(step.path("channel").asString(""))) throw WorkflowStep.invalid(step, "channel has to be SLACK or TEAMS");
            WorkflowStep.required(step, "webhookUrl");
        } else if (!step.path("recipients").isArray() || step.path("recipients").isEmpty()) {
            throw WorkflowStep.invalid(step, "recipients or channel is required");
        }
    }

    @Override
    public JsonNode execute(ObjectNode step, Context context) {
        String title = text(step.path("title")), body = text(step.path("body"));
        ObjectNode output = JsonNodeFactory.instance.objectNode();
        if (step.has("channel")) {
            notifications.post(Channel.valueOf(step.path("channel").asString("")), step.path("webhookUrl").asString(""), title, body);
            return output.put("channel", step.path("channel").asString(""));
        }
        Set<String> recipients = new TreeSet<>();
        step.path("recipients").forEach(r -> recipients.add(text(r).trim().toLowerCase()));
        String object = context.document().path("trigger").path("id").asString("");
        int informed = notifications.notifyUsers(recipients, EventType.WORKFLOW_MESSAGE, Map.of("title", title, "body", body, "workflow", context.workflow()),
                object.isEmpty() ? null : "/objects/" + object, null);
        if (informed == 0) throw new Failure("None of the recipients is a user of this workspace");
        return output.put("recipients", informed);
    }

    private static String text(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? "" : node.isValueNode() ? node.asString() : node.toString();
    }
}
