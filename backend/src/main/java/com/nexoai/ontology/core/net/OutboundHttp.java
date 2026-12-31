package com.nexoai.ontology.core.net;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * HTTP requests to addresses that tenants configure. The connection is made to exactly the addresses
 * that {@link OutboundPolicy} approved, redirects included. Time and response size are limited.
 */
@Component
public class OutboundHttp {

    public static final int DEFAULT_MAX_BYTES = 1024 * 1024;
    private static final Timeout CONNECT_TIMEOUT = Timeout.ofSeconds(5);
    private static final int MAX_REDIRECTS = 3;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    public record Response(int status, String body, Map<String, String> headers) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }

        /** Throws unless the status is 2xx. */
        public Response orFail(String what) {
            if (!ok()) throw new OntologyException(ErrorCode.UPSTREAM_FAILED, what + " answered with HTTP " + status);
            return this;
        }
    }

    private final CloseableHttpClient client;

    public OutboundHttp(OutboundPolicy policy) {
        DnsResolver resolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return policy.resolve(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        this.client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(resolver)
                        .setMaxConnTotal(100).setMaxConnPerRoute(10)
                        .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(CONNECT_TIMEOUT).build())
                        .build())
                .disableRedirectHandling().disableCookieManagement().disableAuthCaching().disableAutomaticRetries()
                .setUserAgent("nexo-ontology")
                .build();
    }

    public Response get(String url, Map<String, String> headers, Duration timeout, int maxBytes) {
        return send("GET", url, headers, null, timeout, maxBytes);
    }

    public Response postJson(String url, Map<String, String> headers, String json, Duration timeout) {
        return send("POST", url, headers, json, timeout, DEFAULT_MAX_BYTES);
    }

    public Response postForm(String url, Map<String, String> form, Duration timeout) {
        return exchange("POST", parse(url), Map.of(), form(form), ContentType.APPLICATION_FORM_URLENCODED, timeout, DEFAULT_MAX_BYTES);
    }

    /** {@code a=1&b=2}, encoded for a body or a query. */
    public static String form(Map<String, String> values) {
        return values.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    /** @throws OntologyException if the address is not allowed or does not answer; any status is returned */
    public Response send(String method, String url, Map<String, String> headers, String json, Duration timeout, int maxBytes) {
        URI target = parse(url);
        Response response = exchange(method, target, headers, json, ContentType.APPLICATION_JSON, timeout, maxBytes);
        for (int i = 0; i < MAX_REDIRECTS && method.equals("GET") && REDIRECTS.contains(response.status()); i++) {
            URI next = parse(target.resolve(response.headers().getOrDefault("Location", "")).toString());
            // Another host must not learn the credentials
            boolean sameHost = next.getHost().equalsIgnoreCase(target.getHost()) && next.getScheme().equals(target.getScheme());
            response = exchange(method, next, sameHost ? headers : Map.of(), null, null, timeout, maxBytes);
            target = next;
        }
        return response;
    }

    private Response exchange(String method, URI uri, Map<String, String> headers, String body, ContentType type, Duration timeout, int maxBytes) {
        HttpUriRequestBase request = new HttpUriRequestBase(method, uri);
        request.setConfig(RequestConfig.custom()
                .setResponseTimeout(Timeout.of(timeout)).setConnectionRequestTimeout(CONNECT_TIMEOUT).build());
        request.setHeader("Accept", "application/json");
        headers.forEach(request::setHeader);
        if (body != null) request.setEntity(new StringEntity(body, type));
        try {
            return client.execute(request, response -> {
                Map<String, String> received = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (Header header : response.getHeaders()) received.merge(header.getName(), header.getValue(), (a, b) -> a + ", " + b);
                return new Response(response.getCode(), read(response.getEntity(), maxBytes), received);
            });
        } catch (IOException e) {
            throw new OntologyException(ErrorCode.UPSTREAM_FAILED, "Request to " + request.getAuthority() + " failed: "
                    + e.getMessage(), e);
        }
    }

    private static URI parse(String url) {
        try {
            URI uri = URI.create(url == null ? "" : url.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((scheme.equals("https") || scheme.equals("http")) && uri.getHost() != null && uri.getUserInfo() == null) return uri;
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Not a valid http or https address");
    }

    private static String read(HttpEntity entity, int maxBytes) throws IOException {
        if (entity == null) return "";
        try (InputStream in = entity.getContent()) {
            if (in == null) return "";
            byte[] content = in.readNBytes(maxBytes + 1);
            if (content.length > maxBytes) throw new IOException("the answer is larger than " + maxBytes + " bytes");
            return new String(content, StandardCharsets.UTF_8);
        }
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }
}
