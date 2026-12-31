package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.notification.Channel;
import com.nexoai.ontology.core.notification.NotificationChannel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Posts an adaptive card to a workflow webhook of Microsoft Teams. Config: {@code webhookUrl}. */
@Component
@RequiredArgsConstructor
public class TeamsChannel implements NotificationChannel {

    private final ObjectMapper mapper;
    private final OutboundHttp http;

    @Override
    public Channel channel() {
        return Channel.TEAMS;
    }

    @Override
    public void send(Message message, ObjectNode config) {
        List<Object> body = new ArrayList<>();
        body.add(Map.of("type", "TextBlock", "size", "Medium", "weight", "Bolder", "wrap", true, "text", SlackChannel.limit(message.title(), 250)));
        if (!message.body().isBlank()) body.add(Map.of("type", "TextBlock", "wrap", true, "text", SlackChannel.limit(message.body(), 5000)));
        Map<String, Object> card = new HashMap<>(Map.of("$schema", "http://adaptivecards.io/schemas/adaptive-card.json", "type", "AdaptiveCard",
                "version", "1.4", "body", body));
        if (message.link() != null) card.put("actions", List.of(Map.of("type", "Action.OpenUrl", "title", "Open", "url", message.link())));
        WebhookMessages.post(http, mapper, config, Map.of("type", "message", "attachments", List.of(Map.of(
                "contentType", "application/vnd.microsoft.card.adaptive", "content", card))), "Microsoft Teams");
    }
}
