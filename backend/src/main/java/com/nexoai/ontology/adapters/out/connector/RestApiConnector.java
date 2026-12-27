package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSourceConnector;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.connector.oauth.OAuthConnections;
import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.net.OutboundPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads lists of JSON objects from an HTTP API.
 *
 * <pre>{"url": "https://api.example.com/customers", "dataPath": "$.data", "idField": "id",
 *  "authToken": "…"  (or "username" and "password", "headers": {"X-Api-Key": "…"}, or "oauthConnectionId"),
 *  "pagination": {"type": "CURSOR", "param": "after", "cursorPath": "$.paging.next.after"},
 *  "incremental": {"param": "updated_since", "field": "updated_at"}}</pre>
 *
 * Kinds of paging: {@code PAGE} (param, start, sizeParam, size), {@code OFFSET} (param, sizeParam, size),
 * {@code CURSOR} (param, cursorPath; without param the path leads to the next address) and
 * {@code LINK_HEADER} (RFC 8288, rel="next").
 */
@Component
@RequiredArgsConstructor
class RestApiConnector implements DataSourceConnector {

    private enum Paging { NONE, PAGE, OFFSET, CURSOR, LINK_HEADER }

    private static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final int MAX_PAGES = 20_000;
    private static final int MAX_ATTEMPTS = 5;
    private static final Duration MAX_PAUSE = Duration.ofSeconds(60);
    private static final int SAMPLE = 200;
    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]+)>\\s*;[^,]*rel\\s*=\\s*\"?next\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH = Pattern.compile("\\$?(\\.?[^.\\[\\]$]+|\\[\\d{1,9}]|\\[\\*])*");

    /** Ends {@link #fetch} early for a sample. */
    private static final class Enough extends RuntimeException {
        Enough() {
            super(null, null, false, false);
        }
    }

    private final OutboundHttp http;
    private final OutboundPolicy policy;
    private final ObjectMapper mapper;
    private final OAuthConnections connections;

    @Override
    public ConnectorType type() {
        return ConnectorType.REST_API;
    }

    @Override
    public Set<String> secrets() {
        return Set.of("authToken", "password", "headers.*");
    }

    @Override
    public void validate(ConnectorConfig config) {
        policy.check(uri(config.required("url")).getHost());
        UUID connection = connection(config);
        if (connection != null) {
            if (config.text("authToken") != null || config.text("username") != null) throw ConnectorConfig.invalid("Use either oauthConnectionId or other credentials");
            connections.check(connection, config.required("url"));
        }
        if (config.names("idField").isEmpty()) throw ConnectorConfig.invalid("idField is required: a field with a stable id");
        path(config.text("dataPath", "$"));
        ConnectorConfig paging = config.section("pagination");
        switch (paging(paging)) {
            case PAGE, OFFSET -> paging.required("param");
            case CURSOR -> path(paging.required("cursorPath"));
            default -> { }
        }
        paging.number("size", 100, 1, 10_000);
        ConnectorConfig incremental = config.section("incremental");
        if (!incremental.values().isEmpty()) {
            incremental.required("param");
            incremental.required("field");
        }
        config.number("timeoutSeconds", 30, 1, 120);
    }

    @Override
    public String target(ConnectorConfig config) {
        URI uri = uri(config.required("url"));
        return origin(uri);
    }

    @Override
    public String test(ConnectorConfig config) {
        validate(config);
        ColumnTypes types = sample(config, 1);
        return "The API answers, " + types.columns().size() + " fields";
    }

    @Override
    public SourceSchema inspect(ConnectorConfig config) {
        return new SourceSchema(sample(config, SAMPLE).columns(), List.of());
    }

    private ColumnTypes sample(ConnectorConfig config, int limit) {
        ColumnTypes types = new ColumnTypes();
        int[] rows = {0};
        try {
            fetch(config, null, new Sink() {
                @Override
                public void accept(SourceRow row) {
                    types.add(row.fields());
                    if (++rows[0] >= limit) throw new Enough();
                }

                @Override
                public void reject(SourceRow row, String reason) {
                    // not part of the sample
                }
            });
        } catch (Enough e) {
            // the sample is complete
        }
        return types;
    }

    @Override
    public Fetched fetch(ConnectorConfig config, String cursor, Sink sink) {
        URI base = uri(config.required("url"));
        String dataPath = config.text("dataPath", "$");
        List<String> idFields = config.names("idField");
        ConnectorConfig paging = config.section("pagination"), incremental = config.section("incremental");
        Paging kind = paging(paging);
        String cursorField = incremental.text("field");
        Map<String, String> headers = headers(config);
        UUID connection = connection(config);
        Duration timeout = Duration.ofSeconds(config.number("timeoutSeconds", 30, 1, 120));
        int size = paging.number("size", 100, 1, 10_000);

        Map<String, String> first = new LinkedHashMap<>();
        if (cursor != null && incremental.text("param") != null) first.put(incremental.text("param"), cursor);
        if (paging.text("sizeParam") != null) first.put(paging.text("sizeParam"), String.valueOf(size));
        int position = kind == Paging.PAGE ? paging.number("start", 1, 0, 1) : 0;
        if (kind == Paging.PAGE || kind == Paging.OFFSET) first.put(paging.text("param"), String.valueOf(position));

        String url = with(base.toString(), first);
        String highest = cursor;
        String previous = null;
        for (int page = 0; url != null; page++) {
            if (page >= MAX_PAGES) throw new ConnectorException("The API returned more than " + MAX_PAGES + " pages");
            OutboundHttp.Response response = get(url, headers, connection, timeout);
            JsonNode body = parse(response.body());
            List<JsonNode> items = items(body, dataPath);
            for (JsonNode item : items) {
                if (!(item instanceof ObjectNode fields)) throw new ConnectorException("At " + dataPath + " there is " + item.getNodeType() + " instead of objects");
                JsonNode changed = cursorField == null ? null : SourceRow.value(fields, cursorField);
                if (changed != null && changed.isValueNode() && !changed.isNull()) highest = later(highest, changed.asString());
                sink.accept(SourceRow.of(fields, idFields));
            }
            url = switch (kind) {
                case NONE -> null;
                case PAGE, OFFSET -> {
                    position += kind == Paging.PAGE ? 1 : items.size();
                    // Without a size the end is reached when a page is empty
                    boolean more = paging.text("sizeParam") == null ? !items.isEmpty() : items.size() >= size;
                    yield more ? with(url, Map.of(paging.text("param"), String.valueOf(position))) : null;
                }
                case CURSOR -> {
                    JsonNode next = at(body, paging.text("cursorPath"));
                    String value = next == null || next.isNull() ? "" : next.asString("");
                    if (value.isEmpty()) yield null;
                    if (value.equals(previous)) throw new ConnectorException("The API returned the same page twice");
                    previous = value;
                    yield paging.text("param") == null ? sameOrigin(base, URI.create(url).resolve(value)) : with(url, Map.of(paging.text("param"), value));
                }
                case LINK_HEADER -> {
                    Matcher link = NEXT_LINK.matcher(response.headers().getOrDefault("Link", ""));
                    if (!link.find()) yield null;
                    String next = sameOrigin(base, URI.create(url).resolve(link.group(1)));
                    if (next.equals(url)) throw new ConnectorException("The API returned the same page twice");
                    yield next;
                }
            };
        }
        return new Fetched(incremental.values().isEmpty() ? null : highest, incremental.values().isEmpty() || cursor == null);
    }

    /** Waits as long as the API asks for when it is overloaded. */
    private OutboundHttp.Response get(String url, Map<String, String> headers, UUID connection, Duration timeout) {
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
            if (!overloaded || attempt == MAX_ATTEMPTS || pause.compareTo(MAX_PAUSE) > 0) {
                throw new ConnectorException("The API answered with HTTP " + response.status());
            }
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ConnectorException("The server is stopping");
            }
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

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body);
        } catch (JacksonException e) {
            throw new ConnectorException("The API did not answer with JSON");
        }
    }

    private static List<JsonNode> items(JsonNode body, String dataPath) {
        JsonNode data = at(body, dataPath);
        if (data == null || data.isNull()) return List.of();
        return data.isArray() ? data.valueStream().toList() : List.of(data);
    }

    /** Follows a path such as {@code $.result.items[0].rows}. */
    static JsonNode at(JsonNode root, String path) {
        JsonNode node = root;
        for (String step : path(path)) {
            if (node == null) return null;
            node = node.isArray() && step.matches("\\d+") ? node.get(Integer.parseInt(step)) : node.get(step);
        }
        return node;
    }

    private static List<String> path(String path) {
        if (!PATH.matcher(path).matches()) throw ConnectorConfig.invalid("Not a valid path: " + path + ". Example: $.data.items");
        List<String> steps = new ArrayList<>();
        for (String step : path.replaceFirst("^\\$", "").replaceAll("\\[\\*]$", "").replaceAll("\\[(\\d+)]", ".$1").split("\\.")) {
            if (step.contains("[")) throw ConnectorConfig.invalid("[*] is possible at the end of a path only");
            if (!step.isEmpty()) steps.add(step);
        }
        return steps;
    }

    /** Later of two points in time, larger of two numbers, or greater of two texts. */
    static String later(String a, String b) {
        if (a == null) return b;
        try {
            return Instant.parse(a).isAfter(Instant.parse(b)) ? a : b;
        } catch (DateTimeException e) {
            if (a.matches("\\d{1,30}") && b.matches("\\d{1,30}")) return new java.math.BigInteger(a).compareTo(new java.math.BigInteger(b)) > 0 ? a : b;
            return a.compareTo(b) > 0 ? a : b;
        }
    }

    private static Paging paging(ConnectorConfig paging) {
        String type = paging.text("type", "NONE");
        try {
            return Paging.valueOf(type);
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("Unknown kind of paging: " + type);
        }
    }

    private static URI uri(String url) {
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

    /** Credentials must not follow a link to another server. */
    private static String sameOrigin(URI base, URI next) {
        if (next.getHost() == null || !origin(base).equals(origin(next))) throw new ConnectorException("The next page is on another server");
        return next.toString();
    }

    /** Sets query parameters, replacing those that exist. */
    static String with(String url, Map<String, String> parameters) {
        int question = url.indexOf('?');
        String query = question < 0 ? "" : url.substring(question + 1);
        List<String> pairs = new ArrayList<>();
        for (String pair : query.split("&")) {
            if (!pair.isEmpty() && parameters.keySet().stream().noneMatch(name -> pair.startsWith(encode(name) + "=") || pair.startsWith(name + "="))) pairs.add(pair);
        }
        parameters.forEach((name, value) -> pairs.add(encode(name) + "=" + encode(value)));
        return (question < 0 ? url : url.substring(0, question)) + (pairs.isEmpty() ? "" : "?" + String.join("&", pairs));
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
