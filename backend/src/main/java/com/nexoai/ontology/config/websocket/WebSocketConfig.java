package com.nexoai.ontology.config.websocket;

import com.nexoai.ontology.core.security.SecurityProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final OntologyWebSocketHandler handler;
    private final WebSocketTicketInterceptor ticketInterceptor;
    private final SecurityProperties properties;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/ontology")
                .addInterceptors(ticketInterceptor)
                // Same origin is always allowed
                .setAllowedOrigins(properties.allowedOrigins().toArray(String[]::new));
    }
}
