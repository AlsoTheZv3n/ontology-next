package com.nexoai.ontology.core.collab;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.object.ObjectStore;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Comments on objects, watched objects and saved searches. */
@Service
@RequiredArgsConstructor
@Transactional
public class CollaborationService {

    public record Comment(UUID id, UUID objectId, String author, String content, List<String> mentions, Instant createdAt) {}

    /** @param query what the user interface needs to repeat the search */
    public record SavedSearch(UUID id, String name, JsonNode query, boolean shared, String owner, Instant createdAt) {}

    private static final Pattern MENTION = Pattern.compile("@([\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+)");
    static final int MAX_MENTIONS = 10;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final NotificationService notifications;
    private final ObjectStore objects;

    /** Informs the users who are mentioned, and those who watch the object. */
    public Comment comment(UUID objectId, String author, String content) {
        objects.get(objectId);
        Set<String> mentions = mentions(content);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO object_comments (id, object_id, author, content, mentions) VALUES (?, ?, ?, ?, ?::jsonb)",
                id, objectId, author, content, mapper.writeValueAsString(mentions));

        Map<String, String> values = Map.of("author", author, "text", content.length() > 300 ? content.substring(0, 300) + "…" : content);
        String link = "/objects/" + objectId;
        notifications.notifyUsers(mentions.stream().filter(m -> !m.equals(author)).toList(), EventType.MENTION, values, link, null);
        List<String> watchers = watchers(objectId).stream().filter(w -> !w.equals(author) && !mentions.contains(w)).toList();
        notifications.notifyUsers(watchers, EventType.WATCH_UPDATE, values, link, null);
        return jdbc.queryForObject("SELECT * FROM object_comments WHERE id = ?", this::comment, id);
    }

    static Set<String> mentions(String content) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = MENTION.matcher(content);
        while (matcher.find() && found.size() < MAX_MENTIONS) found.add(matcher.group(1).toLowerCase(Locale.ROOT));
        return found;
    }

    @Transactional(readOnly = true)
    public List<Comment> comments(UUID objectId) {
        objects.get(objectId);
        return jdbc.query("SELECT * FROM object_comments WHERE object_id = ? ORDER BY created_at DESC LIMIT 500", this::comment, objectId);
    }

    public void watch(UUID objectId, String email, boolean on) {
        objects.get(objectId);
        if (on) jdbc.update("INSERT INTO object_watches (object_id, user_email) VALUES (?, ?) ON CONFLICT DO NOTHING", objectId, email);
        else jdbc.update("DELETE FROM object_watches WHERE object_id = ? AND user_email = ?", objectId, email);
    }

    @Transactional(readOnly = true)
    public List<String> watchers(UUID objectId) {
        objects.get(objectId);
        return jdbc.queryForList("SELECT user_email FROM object_watches WHERE object_id = ? ORDER BY user_email", String.class, objectId);
    }

    public SavedSearch saveSearch(String owner, String name, JsonNode query, boolean shared) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO saved_searches (id, user_email, name, query, is_shared) VALUES (?, ?, ?, ?::jsonb, ?)",
                id, owner, name, query.toString(), shared);
        return jdbc.queryForObject("SELECT * FROM saved_searches WHERE id = ?", this::search, id);
    }

    /** The user's own searches and those that others share. */
    @Transactional(readOnly = true)
    public List<SavedSearch> savedSearches(String user) {
        return jdbc.query("SELECT * FROM saved_searches WHERE user_email = ? OR is_shared ORDER BY name, created_at", this::search, user);
    }

    public void deleteSearch(UUID id, String owner) {
        if (jdbc.update("DELETE FROM saved_searches WHERE id = ? AND user_email = ?", id, owner) == 0) {
            throw OntologyException.notFound("Saved search", id);
        }
    }

    private Comment comment(ResultSet rs, int row) throws SQLException {
        return new Comment(rs.getObject("id", UUID.class), rs.getObject("object_id", UUID.class), rs.getString("author"), rs.getString("content"),
                mapper.readValue(rs.getString("mentions"), new TypeReference<>() {}), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private SavedSearch search(ResultSet rs, int row) throws SQLException {
        return new SavedSearch(rs.getObject("id", UUID.class), rs.getString("name"), mapper.readTree(rs.getString("query")), rs.getBoolean("is_shared"),
                rs.getString("user_email"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
