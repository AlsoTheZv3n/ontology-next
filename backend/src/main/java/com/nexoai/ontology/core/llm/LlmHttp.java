package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.llm.LlmException.Kind;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** JSON over HTTP with a timeout, two retries when the provider is busy, and typed errors. */
final class LlmHttp {

    private static final int RETRIES = 2;

    private final String provider;
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final Map<String, String> headers;
    private final Duration timeout;

    LlmHttp(String provider, HttpClient client, ObjectMapper mapper, Map<String, String> headers, Duration timeout) {
        this.provider = provider;
        this.client = client;
        this.mapper = mapper;
        this.headers = headers;
        this.timeout = timeout;
    }

    JsonNode post(String url, Object body) {
        return exchange(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))));
    }

    JsonNode get(String url) {
        return exchange(HttpRequest.newBuilder(URI.create(url)).GET());
    }

    private JsonNode exchange(HttpRequest.Builder builder) {
        headers.forEach(builder::header);
        HttpRequest request = builder.timeout(timeout).build();
        for (int attempt = 0; ; attempt++) {
            HttpResponse<String> response = send(request);
            int status = response.statusCode();
            if (status >= 200 && status < 300) return parse(response.body());
            boolean busy = status == 429 || status == 503 || status == 529;
            if (!busy || attempt == RETRIES) throw failure(status, response.body());
            pause(Duration.ofSeconds(1L << attempt));
        }
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new LlmException(Kind.UNREACHABLE, provider + " did not answer: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(Kind.UNREACHABLE, "Interrupted while waiting for " + provider, e);
        }
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body);
        } catch (JacksonException e) {
            throw new LlmException(Kind.BAD_ANSWER, provider + " did not answer with JSON", e);
        }
    }

    private LlmException failure(int status, String body) {
        String detail = "";
        try {
            detail = mapper.readTree(body).at("/error/message").asString("");
        } catch (JacksonException e) {
            // no JSON, no detail
        }
        String message = provider + " answered with HTTP " + status + (detail.isEmpty() ? "" : ": " + detail);
        return new LlmException(switch (status) {
            case 401, 403, 404 -> Kind.CONFIGURATION;
            case 429, 529 -> Kind.RATE_LIMITED;
            default -> status >= 500 ? Kind.UNREACHABLE : Kind.BAD_ANSWER;
        }, message);
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
