package com.nexoai.ontology.config.websocket;

import com.nexoai.ontology.core.security.TokenService;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * Authenticates the handshake. Browsers cannot send an Authorization header here, so the client
 * first fetches a ticket (POST /api/v1/me/ws-ticket), valid for 30 seconds, and passes it as
 * {@code ?ticket=}. The ticket binds the session to one tenant.
 */
@Component
@RequiredArgsConstructor
class WebSocketTicketInterceptor implements HandshakeInterceptor {

    static final String TENANT = "tenantId";
    static final String USER = "user";

    private final TokenService tokens;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String ticket = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst("ticket");
        try {
            if (ticket != null) {
                var verified = tokens.verify(ticket, TokenService.Audience.WEBSOCKET);
                attributes.put(TENANT, verified.tenantId());
                attributes.put(USER, verified.name());
                return true;
            }
        } catch (JwtException | IllegalArgumentException e) {
            // falls through to 401
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
        // nothing to do
    }
}
