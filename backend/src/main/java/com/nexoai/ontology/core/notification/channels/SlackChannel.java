package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.notification.Channel;
import com.nexoai.ontology.core.notification.NotificationChannel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Posts to an incoming webhook of Slack. Config: {@code webhookUrl}. */
@Component
@RequiredArgsConstructor
public class SlackChannel implements NotificationChannel {

    private final ObjectMapper mapper;
    private final OutboundHttp http;

    @Override
    public Channel channel() {
        return Channel.SLACK;
    }

    @Override
    public void send(Message message, ObjectNode config) {
        List<Object> blocks = new ArrayList<>();
        blocks.add(Map.of("type", "header", "text", Map.of("type", "plain_text", "text", limit(message.title(), 150))));
        // Plain text: data of objects must not turn into links or mentions of a whole channel
        if (!message.body().isBlank()) blocks.add(Map.of("type", "section", "text", Map.of("type", "plain_text", "text", limit(message.body(), 3000))));
        if (message.link() != null) blocks.add(Map.of("type", "section", "text", Map.of("type", "mrkdwn", "text", "<" + message.link() + ">")));
        WebhookMessages.post(http, mapper, config, Map.of("text", limit(message.title(), 150), "blocks", blocks), "Slack");
    }

    static String limit(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length - 1) + "…";
    }
}
