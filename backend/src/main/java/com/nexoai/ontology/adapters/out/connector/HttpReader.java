package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.connector.oauth.OAuthConnections;
import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.net.OutboundPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** What connectors over HTTP have in common: address, credentials, and patience with a server that is busy. */
@Component
@RequiredArgsConstructor
class HttpReader {

    static final Set<String> SECRETS = Set.of("authToken", "password", "headers.*");
    private static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final int MAX_ATTEMPTS = 5;
    private static final Duration MAX_PAUSE = Duration.ofSeconds(60);

    private final OutboundHttp http;
    private final OutboundPolicy policy;
    private final OAuthConnections connections;

    void validate(ConnectorConfig config) {
        policy.check(uri(config.required("url")).getHost());
        UUID connection = connection(config);
        if (connection != null) {
            if (config.text("authToken") != null || config.text("username") != null) throw ConnectorConfig.invalid("Use either oauthConnectionId or other credentials");
            connections.check(connection, config.required("url"));
        }
        config.number("timeoutSeconds", 30, 1, 120);
    }

    String target(ConnectorConfig config) {
        return origin(uri(config.required("url")));
    }

    Session open(ConnectorConfig config) {
        return new Session(uri(config.required("url")), headers(config), connection(config), Duration.ofSeconds(config.number("timeoutSeconds", 30, 1, 120)));
    }

    /** The requests of one load. */
    @RequiredArgsConstructor
    final class Session {
        private final URI base;
        private final Map<String, String> headers;
        private final UUID connection;
        private final Duration timeout;

        /** Waits as long as the server asks for when it is overloaded. Other answers are returned, also refusals. */
        OutboundHttp.Response get(String url) {
            String refused = null;
            for (int attempt = 1; ; attempt++) {
                // Asked for every page, because a load can take longer than a token is valid
                String token = connection == null ? null : connections.accessToken(connection, refused);
                if (token != null) headers.put("Authorization", "Bearer " + token);
                OutboundHttp.Response response = http.get(url, headers, timeout, MAX_BYTES);
                if (response.ok()) return response;
                if (response.status() == 401 && token != null && refused == null) {
                    refused = token;
                    continue;
                }
                boolean overloaded = response.status() == 429 || response.status() == 503;
                Duration pause = pause(response.headers().get("Retry-After"), attempt);
                if (!overloaded || attempt == MAX_ATTEMPTS || pause.compareTo(MAX_PAUSE) > 0) return response;
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ConnectorException("The server is stopping");
                }
            }
        }

        /** Credentials must not follow a link to another server. */
        String sameServer(URI next) {
            if (next.getHost() == null || !origin(base).equals(origin(next))) throw new ConnectorException("The next page is on another server");
            return next.toString();
        }
    }

    private static Duration pause(String retryAfter, int attempt) {
        try {
            if (retryAfter != null) return Duration.ofSeconds(Long.parseLong(retryAfter.trim()));
        } catch (NumberFormatException e) {
            // a date; the own rhythm is good enough
        }
        return Duration.ofSeconds(1L << attempt);
    }

    private static UUID connection(ConnectorConfig config) {
        String id = config.text("oauthConnectionId");
        try {
            return id == null ? null : UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("oauthConnectionId is not an id");
        }
    }

    private static Map<String, String> headers(ConnectorConfig config) {
        Map<String, String> headers = new LinkedHashMap<>(config.section("headers").entries());
        if (config.text("authToken") != null) headers.put("Authorization", "Bearer " + config.text("authToken"));
        else if (config.text("username") != null) {
            String pair = config.text("username") + ":" + config.text("password", "");
            headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
        }
        return headers;
    }

    static URI uri(String url) {
        try {
            URI uri = URI.create(url);
            if (("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getFragment() == null) return uri;
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw ConnectorConfig.invalid("url has to be a complete http or https address");
    }

    private static String origin(URI uri) {
        return uri.getScheme() + "://" + uri.getHost().toLowerCase() + ":" + uri.getPort();
    }
}
