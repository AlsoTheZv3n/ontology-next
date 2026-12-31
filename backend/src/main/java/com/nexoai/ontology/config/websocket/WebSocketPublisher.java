package com.nexoai.ontology.config.websocket;

import com.nexoai.ontology.core.access.Access;
import com.nexoai.ontology.core.access.AccessPolicy;
import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.core.object.ObjectQueryService;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Delivers change events to the WebSocket sessions of one tenant. An event names an object and says nothing about its values. Whoever
 * may not see the object does not learn that it changed either.
 */
@Component
@Slf4j
public class WebSocketPublisher {

    private final ObjectMapper objectMapper;
    private final AccessPolicy policy;
    private final SchemaCatalog schema;
    private final ObjectQueryService queries;
    private final Map<UUID, Map<String, WebSocketSession>> sessions = new ConcurrentHashMap<>();

    public WebSocketPublisher(ObjectMapper objectMapper, AccessPolicy policy, SchemaCatalog schema, ObjectQueryService queries, MeterRegistry meterRegistry) {
        this.objectMapper = objectMapper;
        this.policy = policy;
        this.schema = schema;
        this.queries = queries;
        meterRegistry.gauge("nexo.websocket.sessions", this, WebSocketPublisher::sessionCount);
    }

    void register(UUID tenantId, WebSocketSession session) {
        sessions.computeIfAbsent(tenantId, t -> new ConcurrentHashMap<>()).put(session.getId(), session);
    }

    void unregister(UUID tenantId, String sessionId) {
        sessions.computeIfPresent(tenantId, (t, open) -> {
            open.remove(sessionId);
            return open.isEmpty() ? null : open;
        });
    }

    public void publish(UUID tenantId, ObjectChangeEvent event) {
        Map<String, WebSocketSession> open = sessions.get(tenantId);
        if (open == null) return;
        TextMessage message = new TextMessage(objectMapper.writeValueAsString(event));
        Map<String, Boolean> allowed = new HashMap<>();
        open.values().forEach(session -> {
            String user = String.valueOf(session.getAttributes().get(WebSocketTicketInterceptor.USER));
            if (!allowed.computeIfAbsent(user, u -> maySee(tenantId, u, event))) return;
            try {
                if (session.isOpen()) session.sendMessage(message);
            } catch (Exception e) {
                log.warn("WebSocket session {} dropped: {}", session.getId(), e.getMessage());
                unregister(tenantId, session.getId());
            }
        });
    }

    private boolean maySee(UUID tenantId, String user, ObjectChangeEvent event) {
        return TenantContext.callAs(tenantId, user, () -> {
            Access access = policy.of(user);
            if (access.full()) return true;
            var type = event.objectType() == null ? null : schema.findType(event.objectType()).orElse(null);
            if (type == null || !access.sees(type.id())) return false;
            return event.objectId() == null || !queries.visible(List.of(event.objectId()), access.rows()).isEmpty();
        });
    }

    int sessionCount() {
        return sessions.values().stream().mapToInt(Map::size).sum();
    }
}
