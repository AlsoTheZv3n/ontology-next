package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.object.ObjectQuery;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQuery.Operator;
import com.nexoai.ontology.core.object.ObjectQuery.Sort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/** Turns GraphQL input objects into queries. */
@Component
@RequiredArgsConstructor
class InputMapper {

    private final ObjectMapper mapper;

    JsonNode json(Object value) {
        return mapper.valueToTree(value);
    }

    List<Filter> filters(List<Map<String, Object>> input) {
        return input == null ? List.of() : input.stream().map(f -> new Filter((String) f.get("property"),
                Operator.valueOf(f.get("operator").toString()), json(f.get("value")))).toList();
    }

    ObjectQuery query(String objectType, List<Map<String, Object>> filter, Map<String, Object> sort,
                      Map<String, Object> pagination) {
        int limit = pagination == null || pagination.get("limit") == null ? 20 : (int) pagination.get("limit");
        String cursor = pagination == null ? null : (String) pagination.get("cursor");
        return new ObjectQuery(objectType, filters(filter),
                sort == null ? null : new Sort((String) sort.get("property"), Boolean.TRUE.equals(sort.get("descending"))),
                limit, cursor == null || cursor.isBlank() ? null : cursor);
    }
}
