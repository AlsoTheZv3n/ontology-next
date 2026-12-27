package com.nexoai.ontology.core.notification;

import com.nexoai.ontology.core.jobs.JobHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.UUID;

/** Sends one notification through one channel. Payload: {@code {"notificationId": "…", "channel": "EMAIL"}}. */
@Component
@RequiredArgsConstructor
class DeliveryJob implements JobHandler {

    private final JdbcTemplate jdbc;
    private final NotificationService notifications;
    private final Texts texts;

    @Override
    public String type() {
        return NotificationService.DELIVER;
    }

    @Override
    public int maxAttempts() {
        return 6;
    }

    @Override
    public void handle(JsonNode payload) {
        UUID id = UUID.fromString(payload.path("notificationId").asString());
        Channel channel = Channel.valueOf(payload.path("channel").asString());
        if (jdbc.update("""
                UPDATE notification_deliveries SET attempts = attempts + 1
                 WHERE notification_id = ? AND channel = ? AND status = 'PENDING'
                """, id, channel.name()) == 0) return;   // delivered already, or the notification is gone
        NotificationChannel.Message message = jdbc.queryForObject("SELECT user_email, title, message, link FROM notifications WHERE id = ?",
                (rs, i) -> new NotificationChannel.Message(rs.getString(1), rs.getString(2), rs.getString(3), notifications.absolute(rs.getString(4)),
                        channel == Channel.EMAIL ? texts.get("footer", notifications.language(rs.getString(1)), Map.of()) : null), id);
        try {
            notifications.send(channel, message);
        } catch (RuntimeException e) {
            jdbc.update("UPDATE notification_deliveries SET last_error = left(?, 1000) WHERE notification_id = ? AND channel = ?", e.getMessage(), id, channel.name());
            throw e;
        }
        jdbc.update("UPDATE notification_deliveries SET status = 'DELIVERED', delivered_at = now(), last_error = NULL WHERE notification_id = ? AND channel = ?",
                id, channel.name());
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        jdbc.update("UPDATE notification_deliveries SET status = 'FAILED' WHERE notification_id = ?::uuid AND channel = ?",
                payload.path("notificationId").asString(), payload.path("channel").asString());
    }
}
