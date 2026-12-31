package com.nexoai.ontology.core.notification;

import com.nexoai.ontology.core.crypto.SecretFields;
import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.Role;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Informs people of a workspace. Every notification appears in the application; whoever wants it also gets
 * it by e-mail, Slack or Teams. Deliveries are jobs, so they happen after the commit and are repeated.
 */
@Service
@Transactional
public class NotificationService implements SecretHolder {

    static final String DELIVER = "NOTIFY", DIGEST = "NOTIFY_DIGEST";
    private static final List<String> SECRETS = List.of("webhookUrl");

    public record Settings(String language, List<Preference> channels, List<Channel> available) {}

    record Recipient(String email, String language) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final JobQueue jobs;
    private final Texts texts;
    private final SecretFields secretFields;
    private final Clock clock;
    private final LocalTime digestTime;
    private final String publicUrl;
    private final Map<Channel, NotificationChannel> channels;

    NotificationService(JdbcTemplate jdbc, ObjectMapper mapper, JobQueue jobs, Texts texts, SecretFields secretFields, Clock clock,
                        @Value("${nexo.mail.digest-time:06:00}") String digestTime, @Value("${nexo.public-url:}") String publicUrl,
                        List<NotificationChannel> channels) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.jobs = jobs;
        this.texts = texts;
        this.secretFields = secretFields;
        this.clock = clock;
        this.digestTime = LocalTime.parse(digestTime);
        this.publicUrl = publicUrl.replaceAll("/+$", "");
        this.channels = channels.stream().collect(Collectors.toMap(NotificationChannel::channel, Function.identity()));
    }

    // Informing ------------------------------------------------------------------------------------

    /**
     * Informs users with these addresses; others are left out.
     *
     * @param link  path in the user interface, or null
     * @param dedup as long as a person has an unread notification with this key, there is no second one; or null
     * @return number of users
     */
    public int notifyUsers(Collection<String> emails, EventType event, Map<String, ?> values, String link, String dedup) {
        List<Recipient> recipients = jdbc.query("SELECT email, language FROM tenant_users WHERE is_active AND email = ANY(?)",
                NotificationService::recipient, (Object) emails.toArray(String[]::new));
        recipients.forEach(r -> create(r, event, values, link, dedup));
        return recipients.size();
    }

    /** Informs everyone whose role has the permission, except one person. */
    public void notifyHolders(Permission permission, String except, EventType event, Map<String, ?> values, String link, String dedup) {
        String[] roles = Arrays.stream(Role.values()).filter(r -> r.permissions().contains(permission)).map(Enum::name).toArray(String[]::new);
        jdbc.query("SELECT email, language FROM tenant_users WHERE is_active AND role = ANY(?) AND email IS DISTINCT FROM ?",
                NotificationService::recipient, roles, except).forEach(r -> create(r, event, values, link, dedup));
    }

    private void create(Recipient recipient, EventType event, Map<String, ?> values, String link, String dedup) {
        UUID id = UUID.randomUUID();
        String title = texts.get(event + ".title", recipient.language(), values), body = texts.get(event + ".body", recipient.language(), values);
        int created = jdbc.update("""
                INSERT INTO notifications (id, user_email, type, title, message, link, dedup_key) VALUES (?, ?, ?, left(?, 500), left(?, 10000), ?, ?)
                ON CONFLICT (tenant_id, user_email, dedup_key) WHERE NOT is_read AND dedup_key IS NOT NULL DO NOTHING
                """, id, recipient.email(), event.name(), title, body, link, dedup);
        if (created == 0) return;
        for (Preference preference : preferences(recipient.email())) {
            if (!preference.wants(event)) continue;
            boolean digest = preference.digest() && preference.channel() == Channel.EMAIL;
            jdbc.update("INSERT INTO notification_deliveries (notification_id, channel, status) VALUES (?, ?, ?)",
                    id, preference.channel().name(), digest ? "DIGEST" : "PENDING");
            if (digest) jobs.enqueue(DIGEST, recipient.email(), Map.of("email", recipient.email()), untilDigest());
            else jobs.enqueue(DELIVER, Map.of("notificationId", id, "channel", preference.channel()));
        }
    }

    private Duration untilDigest() {
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        OffsetDateTime next = now.with(digestTime);
        return Duration.between(now, next.isAfter(now) ? next : next.plusDays(1));
    }

    /** Posts to a room directly, for a workflow. */
    @Transactional(readOnly = true)
    public void post(Channel channel, String webhookUrl, String title, String body) {
        channels.get(channel).send(new NotificationChannel.Message(null, title, body, null, null),
                JsonNodeFactory.instance.objectNode().put("webhookUrl", webhookUrl));
    }

    // Reading --------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<Notification> list(String email, boolean unreadOnly, int limit) {
        return jdbc.query("SELECT * FROM notifications WHERE user_email = ? AND (NOT ? OR NOT is_read) ORDER BY created_at DESC LIMIT ?",
                (rs, i) -> new Notification(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("title"), rs.getString("message"),
                        rs.getString("link"), rs.getBoolean("is_read"), rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                email, unreadOnly, Math.clamp(limit, 1, 200));
    }

    public void markRead(String email, UUID id) {
        if (jdbc.update("UPDATE notifications SET is_read = TRUE WHERE id = ? AND user_email = ?", id, email) == 0) {
            throw OntologyException.notFound("Notification", id);
        }
    }

    public void markAllRead(String email) {
        jdbc.update("UPDATE notifications SET is_read = TRUE WHERE user_email = ? AND NOT is_read", email);
    }

    // Settings -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Settings settings(String email) {
        String language = jdbc.queryForList("SELECT language FROM tenant_users WHERE email = ?", String.class, email).stream().findFirst().orElse("en");
        List<Preference> masked = preferences(email).stream().map(p -> new Preference(p.channel(), p.events(), p.digest(),
                secretFields.mask(p.config(), SECRETS))).toList();
        return new Settings(language, masked, channels.values().stream().filter(NotificationChannel::available)
                .map(NotificationChannel::channel).sorted().toList());
    }

    /** Replaces the settings. A masked webhook address keeps its value. */
    public Settings saveSettings(String email, String language, List<Preference> preferences) {
        if (jdbc.update("UPDATE tenant_users SET language = ?, updated_at = now() WHERE email = ?", language, email) == 0) {
            throw new OntologyException(ErrorCode.CONFLICT, "Only users have notification settings");
        }
        Map<Channel, Preference> stored = preferences(email).stream().collect(Collectors.toMap(Preference::channel, Function.identity()));
        jdbc.update("DELETE FROM notification_preferences WHERE user_email = ?", email);
        for (Preference preference : preferences) {
            ObjectNode config = preference.config() == null ? JsonNodeFactory.instance.objectNode() : preference.config();
            ObjectNode sealed = secretFields.sealChanged(config, stored.containsKey(preference.channel())
                    ? stored.get(preference.channel()).config() : JsonNodeFactory.instance.objectNode(), SECRETS);
            if (preference.channel() != Channel.EMAIL && !sealed.has("webhookUrl")) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, preference.channel() + " needs a webhookUrl");
            }
            jdbc.update("INSERT INTO notification_preferences (user_email, channel, event_types, config, digest) VALUES (?, ?, ?::jsonb, ?::jsonb, ?)",
                    email, preference.channel().name(), mapper.writeValueAsString(preference.events() == null ? List.of() : preference.events()),
                    sealed.toString(), preference.digest());
        }
        return settings(email);
    }

    List<Preference> preferences(String email) {
        return jdbc.query("SELECT * FROM notification_preferences WHERE user_email = ? ORDER BY channel", this::preference, email);
    }

    @Override
    public int reseal() {
        record Row(UUID id, ObjectNode config) {}
        int changed = 0;
        for (Row row : jdbc.query("SELECT id, config FROM notification_preferences", (rs, i) ->
                new Row(rs.getObject(1, UUID.class), (ObjectNode) mapper.readTree(rs.getString(2))))) {
            ObjectNode sealed = secretFields.reseal(row.config(), SECRETS);
            if (!sealed.equals(row.config())) changed += jdbc.update("UPDATE notification_preferences SET config = ?::jsonb WHERE id = ?", sealed.toString(), row.id());
        }
        return changed;
    }

    // For the delivery jobs ------------------------------------------------------------------------

    /** Sends through the channel the person has set up; nothing happens if they removed it meanwhile. */
    void send(Channel channel, NotificationChannel.Message message) {
        preferences(message.recipient()).stream().filter(p -> p.channel() == channel).findFirst()
                .ifPresent(p -> channels.get(channel).send(message, secretFields.open(p.config(), SECRETS)));
    }

    String absolute(String link) {
        return link == null || publicUrl.isEmpty() ? null : publicUrl + link;
    }

    String language(String email) {
        return jdbc.queryForList("SELECT language FROM tenant_users WHERE email = ?", String.class, email).stream().findFirst().orElse("en");
    }

    private Preference preference(ResultSet rs, int row) throws SQLException {
        List<String> names = mapper.readValue(rs.getString("event_types"), new TypeReference<>() {});
        List<String> known = Arrays.stream(EventType.values()).map(Enum::name).toList();
        return new Preference(Channel.valueOf(rs.getString("channel")), names.stream().filter(known::contains).map(EventType::valueOf).toList(),
                rs.getBoolean("digest"), (ObjectNode) mapper.readTree(rs.getString("config")));
    }

    private static Recipient recipient(ResultSet rs, int row) throws SQLException {
        return new Recipient(rs.getString(1), rs.getString(2));
    }
}
