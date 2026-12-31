package com.nexoai.ontology.security;

import com.nexoai.ontology.config.websocket.WebSocketPublisher;
import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebSocketIT extends IntegrationTest {

    @Autowired
    WebSocketPublisher publisher;

    private static final class Inbox implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            messages.add(data.toString());
            socket.request(1);
            return null;
        }
    }

    private Inbox connect(String ticket, String origin) {
        Inbox inbox = new Inbox();
        URI uri = URI.create(anonymous.baseUrl().replace("http", "ws") + "/ws/ontology?ticket=" + ticket);
        var builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (origin != null) builder.header("Origin", origin);
        builder.buildAsync(uri, inbox).join();
        return inbox;
    }

    private static String ticket(Api api) {
        return api.post("/api/v1/me/ws-ticket", null).expect(200).json().path("ticket").asString();
    }

    @Test
    void events_reach_only_the_tenant_they_belong_to() throws Exception {
        TestTenant a = newTenant(), b = newTenant();
        Inbox inboxA = connect(ticket(a.api()), null), inboxB = connect(ticket(b.api()), "https://app.nexo.example");
        UUID id = UUID.randomUUID();
        // The server registers a session after the handshake response is already on its way
        String received = null;
        for (int i = 0; i < 50 && received == null; i++) {
            publisher.publish(a.id(), ObjectChangeEvent.of("CREATED", id, "Customer"));
            received = inboxA.messages.poll(100, TimeUnit.MILLISECONDS);
        }
        assertThat(received).contains(id.toString()).contains("Customer").contains("CREATED");
        assertThat(inboxB.messages.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void the_handshake_needs_a_ticket_and_an_allowed_origin() {
        TestTenant t = newTenant();
        assertThatThrownBy(() -> connect("", null)).isInstanceOf(CompletionException.class);
        assertThatThrownBy(() -> connect(t.api().token(), null)).isInstanceOf(CompletionException.class);
        assertThatThrownBy(() -> connect(ticket(t.api()), "https://evil.example")).isInstanceOf(CompletionException.class);
    }
}
