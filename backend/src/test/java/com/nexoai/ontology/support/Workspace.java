package com.nexoai.ontology.support;

import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Shorthand for what most integration tests need: types, objects, links, and waiting for jobs. */
public record Workspace(Api api) {

    /** @param properties each one as {@code name:TYPE}, with {@code *} for required and {@code #} for the primary key */
    public String type(String name, String... properties) {
        return type(name, Map.of(), properties);
    }

    public String type(String name, Map<String, Object> more, String... properties) {
        List<Map<String, Object>> definitions = new ArrayList<>();
        for (String property : properties) {
            String[] parts = property.split(":");
            String type = parts[1].replaceAll("[*#]", "");
            Map<String, Object> definition = new HashMap<>(Map.of("apiName", parts[0], "displayName", parts[0],
                    "dataType", type.startsWith("ENUM") ? "ENUM" : type,
                    "isRequired", parts[1].contains("*"), "isPrimaryKey", parts[1].contains("#")));
            if (type.startsWith("ENUM")) {
                definition.put("enumValues", Arrays.asList(type.substring(5, type.length() - 1).split("/")));
            }
            definitions.add(definition);
        }
        Map<String, Object> body = new HashMap<>(Map.of("apiName", name, "displayName", name, "properties", definitions));
        body.putAll(more);
        return api.post("/api/v1/ontology/object-types", body).expect(201).json().path("id").asString();
    }

    public String linkType(String name, String sourceTypeId, String targetTypeId, String cardinality) {
        return api.post("/api/v1/ontology/link-types", Map.of("apiName", name, "displayName", name,
                "sourceObjectTypeId", sourceTypeId, "targetObjectTypeId", targetTypeId, "cardinality", cardinality))
                .expect(201).json().path("id").asString();
    }

    public String object(String type, Map<String, ?> properties) {
        return api.post("/api/v1/objects", Map.of("objectType", type, "properties", properties))
                .expect(201).json().path("id").asString();
    }

    public String link(String type, String source, String target) {
        return api.post("/api/v1/links", Map.of("linkType", type, "sourceId", source, "targetId", target))
                .expect(201).json().path("id").asString();
    }

    public JsonNode get(String id) {
        return api.get("/api/v1/objects/" + id).expect(200).json();
    }

    /** {@code searchObjects} with arguments in GraphQL notation, such as {@code filter: {…}}. */
    public JsonNode search(String type, String arguments) {
        return api.graphql("{ searchObjects(objectType: \"" + type + "\"" + (arguments.isEmpty() ? "" : ", " + arguments)
                + ") { items { id properties version } totalCount hasNextPage cursor } }", Map.of()).data("searchObjects");
    }

    public List<String> values(JsonNode page, String property) {
        return page.path("items").valueStream().map(i -> i.path("properties").path(property).asString("")).toList();
    }

    public static void eventually(BooleanSupplier condition) {
        eventually(Duration.ofSeconds(60), condition);   // work in the background takes its time on a busy machine
    }

    public static void eventually(Duration limit, BooleanSupplier condition) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("The condition did not become true in " + limit.toSeconds() + " seconds");
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
