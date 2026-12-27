package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.OutboundHttp;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nexoai.ontology.core.notification.NotificationChannel;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

/** Posts to an incoming webhook of Microsoft Teams. Config: {@code webhookUrl}. */
@Component
@RequiredArgsConstructor
public class TeamsChannel implements NotificationChannel {

    private final ObjectMapper mapper;
    private final OutboundHttp http;


    @Override public String name() { return "TEAMS"; }

    @Override
    public DeliveryResult send(NotificationRequest req, JsonNode cfg) {
        String url = cfg == null ? "" : cfg.path("webhookUrl").asString("");
        if (url.isBlank()) return DeliveryResult.fail("no webhookUrl configured");

        Map<String, Object> payload = Map.of(
                "@type", "MessageCard",
                "@context", "https://schema.org/extensions",
                "summary", req.title(),
                "themeColor", "0076D7",
                "title", req.title(),
                "text", req.body() == null ? "" : req.body()
        );
        try {
            OutboundHttp.Response response = http.postJson(url, Map.of(), mapper.writeValueAsString(payload), Duration.ofSeconds(10));
            return response.ok() ? DeliveryResult.ok() : DeliveryResult.fail("HTTP " + response.status());
        } catch (OntologyException e) {
            return DeliveryResult.fail(e.getMessage());
        }
    }
}
