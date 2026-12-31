package com.nexoai.ontology.config.websocket;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.UUID;

/** Server-to-client only: messages from the client are ignored. */
@Component
@RequiredArgsConstructor
public class OntologyWebSocketHandler extends TextWebSocketHandler {

    private static final int SEND_TIMEOUT_MS = 5_000;
    private static final int BUFFER_BYTES = 256 * 1024;

    private final WebSocketPublisher publisher;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        UUID tenantId = (UUID) session.getAttributes().get(WebSocketTicketInterceptor.TENANT);
        // Sessions are not thread-safe, and one slow client must not hold up the others
        publisher.register(tenantId, new ConcurrentWebSocketSessionDecorator(session, SEND_TIMEOUT_MS, BUFFER_BYTES));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        publisher.unregister((UUID) session.getAttributes().get(WebSocketTicketInterceptor.TENANT), session.getId());
    }
}
