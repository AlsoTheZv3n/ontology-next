package com.nexoai.ontology.config.websocket;

import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Delivers change events to the WebSocket sessions of one tenant. */
@Component
@Slf4j
public class WebSocketPublisher {

    private final ObjectMapper objectMapper;
    private final Map<UUID, Map<String, WebSocketSession>> sessions = new ConcurrentHashMap<>();

    public WebSocketPublisher(ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.objectMapper = objectMapper;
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
        open.values().forEach(session -> {
            try {
                if (session.isOpen()) session.sendMessage(message);
            } catch (Exception e) {
                log.warn("WebSocket session {} dropped: {}", session.getId(), e.getMessage());
                unregister(tenantId, session.getId());
            }
        });
    }

    int sessionCount() {
        return sessions.values().stream().mapToInt(Map::size).sum();
    }
}
