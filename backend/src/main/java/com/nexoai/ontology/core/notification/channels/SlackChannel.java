package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.OutboundHttp;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nexoai.ontology.core.notification.NotificationChannel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Posts to an incoming webhook of Slack. Config: {@code webhookUrl}. */
@Component
@RequiredArgsConstructor
public class SlackChannel implements NotificationChannel {

    private final ObjectMapper mapper;
    private final OutboundHttp http;

    @Override public String name() { return "SLACK"; }

    @Override
    public DeliveryResult send(NotificationRequest req, JsonNode cfg) {
        String url = cfg == null ? "" : cfg.path("webhookUrl").asString("");
        if (url.isBlank()) return DeliveryResult.fail("no webhookUrl configured");

        Map<String, Object> payload = Map.of(
                "text", req.title(),
                "blocks", List.of(
                        Map.of("type", "header", "text",
                                Map.of("type", "plain_text", "text", req.title(), "emoji", true)),
                        Map.of("type", "section", "text",
                                Map.of("type", "mrkdwn", "text", req.body() == null ? "" : req.body())),
                        Map.of("type", "context", "elements", List.of(
                                Map.of("type", "mrkdwn",
                                        "text", "Event: `" + req.eventType() + "` | Tenant `"
                                                + req.tenantId() + "`")))
                )
        );
        try {
            OutboundHttp.Response response = http.postJson(url, Map.of(), mapper.writeValueAsString(payload), Duration.ofSeconds(10));
            return response.ok() ? DeliveryResult.ok() : DeliveryResult.fail("HTTP " + response.status());
        } catch (OntologyException e) {
            return DeliveryResult.fail(e.getMessage());
        }
    }
}
