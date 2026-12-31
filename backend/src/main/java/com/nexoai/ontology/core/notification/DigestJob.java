package com.nexoai.ontology.core.notification;

import com.nexoai.ontology.core.jobs.JobHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Sends a day's notifications of one person in one e-mail. Payload: {@code {"email": "…"}}. */
@Component
@RequiredArgsConstructor
class DigestJob implements JobHandler {

    private static final int MAX_ENTRIES = 100;

    private record Entry(UUID delivery, String title, String body, String link) {}

    private final JdbcTemplate jdbc;
    private final NotificationService notifications;
    private final Texts texts;

    @Override
    public String type() {
        return NotificationService.DIGEST;
    }

    @Override
    public void handle(JsonNode payload) {
        String email = payload.path("email").asString();
        List<Entry> entries = jdbc.query("""
                SELECT d.id, n.title, n.message, n.link FROM notification_deliveries d JOIN notifications n ON n.id = d.notification_id
                 WHERE d.status = 'DIGEST' AND n.user_email = ? ORDER BY n.created_at
                """, (rs, i) -> new Entry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)), email);
        if (entries.isEmpty()) return;
        String language = notifications.language(email);
        String text = entries.stream().limit(MAX_ENTRIES).map(e -> "• " + e.title() + (e.body().isBlank() ? "" : "\n  " + e.body().replace("\n", "\n  "))
                + (notifications.absolute(e.link()) == null ? "" : "\n  " + notifications.absolute(e.link()))).collect(Collectors.joining("\n\n"));
        notifications.send(Channel.EMAIL, new NotificationChannel.Message(email, texts.get("digest.title", language, Map.of("count", entries.size())),
                text, null, texts.get("digest.footer", language, Map.of())));
        jdbc.update("UPDATE notification_deliveries SET status = 'DELIVERED', delivered_at = now(), attempts = attempts + 1 WHERE id = ANY(?)",
                (Object) entries.stream().map(Entry::delivery).toArray(UUID[]::new));
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        jdbc.update("""
                UPDATE notification_deliveries d SET status = 'FAILED', last_error = left(?, 1000)
                  FROM notifications n WHERE n.id = d.notification_id AND d.status = 'DIGEST' AND n.user_email = ?
                """, error, payload.path("email").asString());
    }
}
