package com.nexoai.ontology.core.object;

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * A search for objects of one type.
 *
 * @param filters all of them have to match
 * @param sort    null for newest first
 * @param cursor  from the previous page, or null for the first one
 */
public record ObjectQuery(String objectType, List<Filter> filters, Sort sort, int limit, String cursor) {

    public enum Operator {
        EQUALS, NOT_EQUALS, GREATER_THAN, GREATER_OR_EQUAL, LESS_THAN, LESS_OR_EQUAL, CONTAINS, IN, IS_NULL
    }

    public record Filter(String property, Operator operator, JsonNode value) {}

    public record Sort(String property, boolean descending) {}

    public ObjectQuery {
        filters = filters == null ? List.of() : List.copyOf(filters);
    }

    public static ObjectQuery all(String objectType, int limit) {
        return new ObjectQuery(objectType, List.of(), null, limit, null);
    }
}
