package com.nexoai.ontology.core.net;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.support.StubServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboundHttpTest {

    private final StubServer server = new StubServer();
    private final OutboundHttp strict = new OutboundHttp(new OutboundPolicy(List.of(), List.of()));
    private final OutboundHttp relaxed = new OutboundHttp(new OutboundPolicy(List.of("localhost"), List.of()));

    @AfterEach
    void stop() {
        server.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "0.0.0.0", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "198.18.0.1",
            "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fd00:ec2::254", "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::"})
    void internal_addresses_are_refused(String address) throws Exception {
        assertThat(OutboundPolicy.isPublic(InetAddress.getByName(address))).isFalse();
        String host = address.contains(":") ? "[" + address + "]" : address;
        assertThatThrownBy(() -> strict.get("http://" + host + "/", Map.of(), Duration.ofSeconds(1), 100)).isInstanceOf(OntologyException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "100.63.0.1", "172.32.0.1", "2606:4700::1111", "64:ff9b::808:808"})
    void public_addresses_are_allowed(String address) throws Exception {
        assertThat(OutboundPolicy.isPublic(InetAddress.getByName(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "file:///etc/passwd", "ftp://example.com", "gopher://x", "http://", "//x", "http://user:pw@example.com/", "not a url"})
    void only_plain_http_addresses_are_accepted(String url) {
        assertThatThrownBy(() -> relaxed.get(url, Map.of(), Duration.ofSeconds(1), 100)).isInstanceOf(OntologyException.class)
                .hasMessageContaining("Not a valid");
    }

    @Test
    void names_are_resolved_before_the_decision() {
        assertThatThrownBy(() -> strict.get(server.url("/"), Map.of(), Duration.ofSeconds(1), 100)).hasMessageContaining("not a public address");
        assertThat(server.requests()).isEmpty();
        server.otherwise(200, "ok");
        assertThat(relaxed.get(server.url("/"), Map.of(), Duration.ofSeconds(1), 100).body()).isEqualTo("ok");
    }

    @Test
    void redirects_are_checked_like_the_first_address() {
        server.answer(r -> new StubServer.Answer(302, "", Map.of("Location", "http://127.0.0.1:1/secret")));
        assertThatThrownBy(() -> relaxed.get(server.url("/"), Map.of(), Duration.ofSeconds(1), 100)).hasMessageContaining("not a public address");
        server.answer(r -> r.path().equals("/a") ? new StubServer.Answer(302, "", Map.of("Location", "/b")) : new StubServer.Answer(200, r.path(), Map.of()));
        assertThat(relaxed.get(server.url("/a"), Map.of("X-Key", "k"), Duration.ofSeconds(1), 100).body()).isEqualTo("/b");
        server.answer(r -> new StubServer.Answer(302, "", Map.of("Location", "/loop")));
        assertThat(relaxed.get(server.url("/loop"), Map.of(), Duration.ofSeconds(1), 100).status()).isEqualTo(302);
    }

    @Test
    void time_and_size_are_limited() {
        server.otherwise(200, "x".repeat(101));
        assertThatThrownBy(() -> relaxed.get(server.url("/"), Map.of(), Duration.ofSeconds(1), 100)).hasMessageContaining("larger than 100 bytes");
        server.answer(r -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new StubServer.Answer(200, "", Map.of());
        });
        long start = System.nanoTime();
        assertThatThrownBy(() -> relaxed.get(server.url("/"), Map.of(), Duration.ofMillis(300), 100)).isInstanceOf(OntologyException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }
}
