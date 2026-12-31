package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSourceConnector;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.connector.fhir.FhirMapper;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads resources of a FHIR R4 server.
 *
 * <pre>{"url": "https://fhir.example.com/fhir", "authToken": "…" (or like REST_API), "resourceTypes": ["Patient", "Condition"], "pageSize": 200}</pre>
 *
 * Later loads ask with {@code _lastUpdated} for what changed since the newest resource that was seen of each type.
 */
@Component
@RequiredArgsConstructor
class FhirConnector implements DataSourceConnector {

    private static final int MAX_PAGES = 100_000;

    private final HttpReader http;
    private final ObjectMapper mapper;

    @Override
    public ConnectorType type() {
        return ConnectorType.FHIR;
    }

    @Override
    public Set<String> secrets() {
        return HttpReader.SECRETS;
    }

    static List<String> resourceTypes(ConnectorConfig config) {
        List<String> wanted = config.names("resourceTypes");
        if (wanted.isEmpty()) return FhirMapper.RESOURCE_TYPES;
        List<String> unknown = wanted.stream().filter(t -> !FhirMapper.RESOURCE_TYPES.contains(t)).toList();
        if (!unknown.isEmpty()) throw ConnectorConfig.invalid("Not supported: " + String.join(", ", unknown) + ". Possible are " + String.join(", ", FhirMapper.RESOURCE_TYPES));
        if (wanted.contains("Observation") && !wanted.contains("Patient")) throw ConnectorConfig.invalid("Observation needs Patient, because results belong to patients");
        return FhirMapper.RESOURCE_TYPES.stream().filter(wanted::contains).toList();   // in the order in which they depend on each other
    }

    @Override
    public void validate(ConnectorConfig config) {
        http.validate(config);
        resourceTypes(config);
        config.number("pageSize", 200, 1, 1_000);
    }

    @Override
    public String target(ConnectorConfig config) {
        return http.target(config);
    }

    @Override
    public String test(ConnectorConfig config) {
        validate(config);
        JsonNode capabilities = get(http.open(config), base(config) + "/metadata");
        String version = capabilities.path("fhirVersion").asString("");
        if (!version.startsWith("4.")) throw new ConnectorException("The server speaks FHIR " + (version.isEmpty() ? "of an unknown version" : version) + ", R4 is needed");
        String software = capabilities.path("software").path("name").asString("The server");
        return software + " answers with FHIR " + version;
    }

    @Override
    public SourceSchema inspect(ConnectorConfig config) {
        validate(config);
        return new SourceSchema(resourceTypes(config).stream().map(t -> new Column(t, "resource", false)).toList(), List.of());
    }

    @Override
    public Fetched fetch(ConnectorConfig config, String cursor, Sink sink) {
        HttpReader.Session session = http.open(config);
        ObjectNode since = cursor == null ? mapper.createObjectNode() : (ObjectNode) mapper.readTree(cursor);
        ObjectNode newest = since.deepCopy();
        int size = config.number("pageSize", 200, 1, 1_000);
        boolean complete = cursor == null;
        for (String type : resourceTypes(config)) {
            String address = base(config) + "/" + type, from = since.path(type).asString(null);
            long expected = count(session, address, from);
            Set<String> seen = new HashSet<>();
            while (true) {
                int before = seen.size();
                Map<String, String> query = new LinkedHashMap<>(Map.of("_count", String.valueOf(size), "_sort", "_lastUpdated"));
                if (from != null) query.put("_lastUpdated", "ge" + from);
                search(session, type, RestApiConnector.with(address, query), seen, newest, sink);
                if (seen.size() >= expected) break;
                // Servers end a long search early without saying so. The next one begins where it ended.
                from = newest.path(type).asString(null);
                if (seen.size() == before || from == null) throw new ConnectorException("The server returned " + seen.size() + " of " + expected + " records of the type " + type);
            }
        }
        return new Fetched(newest.isEmpty() ? cursor : newest.toString(), complete);
    }

    private void search(HttpReader.Session session, String type, String first, Set<String> seen, ObjectNode newest, Sink sink) {
        String url = first;
        for (int page = 0; url != null; page++) {
            if (page >= MAX_PAGES) throw new ConnectorException("The server returned more than " + MAX_PAGES + " pages");
            JsonNode bundle = get(session, url);
            if (!bundle.path("resourceType").asString("").equals("Bundle")) throw new ConnectorException("The server did not answer with a Bundle for " + type);
            for (JsonNode entry : bundle.path("entry")) {
                if (!(entry.path("resource") instanceof ObjectNode resource) || !resource.path("resourceType").asString("").equals(type)) continue;   // hints of the server
                String updated = resource.path("meta").path("lastUpdated").asString(null);
                if (updated != null) newest.put(type, RestApiConnector.later(newest.path(type).asString(null), updated));
                String id = resource.path("id").asString("");
                if (id.isEmpty()) sink.accept(new SourceRow(null, resource));
                else if (seen.add(id)) sink.accept(new SourceRow(type + "/" + id, resource));
            }
            url = next(session, url, bundle);
        }
    }

    /** How many records there are, or 0 if the server does not say. */
    private long count(HttpReader.Session session, String address, String since) {
        Map<String, String> query = new LinkedHashMap<>(Map.of("_summary", "count"));
        if (since != null) query.put("_lastUpdated", "ge" + since);
        try {
            return get(session, RestApiConnector.with(address, query)).path("total").asLong(0);
        } catch (ConnectorException e) {
            return 0;   // if it is not only this question that the server refuses, the search says so
        }
    }

    private static String next(HttpReader.Session session, String current, JsonNode bundle) {
        for (JsonNode link : bundle.path("link")) {
            if (!link.path("relation").asString("").equals("next")) continue;
            String next = session.sameServer(URI.create(current).resolve(link.path("url").asString("")));
            if (next.equals(current)) throw new ConnectorException("The server returned the same page twice");
            return next;
        }
        return null;
    }

    private JsonNode get(HttpReader.Session session, String url) {
        var response = session.get(url);
        JsonNode body = null;
        try {
            body = mapper.readTree(response.body());
        } catch (JacksonException e) {
            // reported below
        }
        if (response.ok() && body != null) return body;
        if (body != null && body.path("resourceType").asString("").equals("OperationOutcome")) {
            JsonNode issue = body.path("issue").path(0);
            String reason = issue.path("diagnostics").asString(issue.path("details").path("text").asString(issue.path("code").asString("")));
            throw new ConnectorException("The server refused the request (HTTP " + response.status() + "): " + (reason.length() > 300 ? reason.substring(0, 300) : reason));
        }
        throw new ConnectorException(response.ok() ? "The server did not answer with JSON" : "The server answered with HTTP " + response.status());
    }

    static String base(ConnectorConfig config) throws OntologyException {
        return config.required("url").replaceAll("/+$", "");
    }
}
