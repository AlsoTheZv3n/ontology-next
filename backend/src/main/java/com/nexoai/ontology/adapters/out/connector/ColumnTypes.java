package com.nexoai.ontology.adapters.out.connector;

import com.nexoai.ontology.core.connector.DataSourceConnector.Column;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Guesses property types from sample records of a source that does not declare any. */
final class ColumnTypes {

    private static final Pattern INTEGER = Pattern.compile("[+-]?(0|[1-9]\\d{0,17})");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?\\d{1,30}\\.\\d{1,30}");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DATETIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}.*");

    private final Map<String, String> types = new LinkedHashMap<>();
    private final Map<String, Integer> present = new LinkedHashMap<>();
    private int rows;

    void add(ObjectNode row) {
        rows++;
        add("", row, 0);
    }

    private void add(String prefix, ObjectNode node, int depth) {
        node.properties().forEach(e -> {
            String name = prefix + e.getKey();
            if (e.getValue() instanceof ObjectNode nested && depth < 3 && !nested.isEmpty()) {
                add(name + ".", nested, depth + 1);
                return;
            }
            String type = guess(e.getValue());
            types.merge(name, type == null ? "" : type, ColumnTypes::widen);
            if (type != null) present.merge(name, 1, Integer::sum);
        });
    }

    List<Column> columns() {
        List<Column> columns = new ArrayList<>();
        types.forEach((name, type) -> columns.add(new Column(name, type.isEmpty() ? "STRING" : type, present.getOrDefault(name, 0) < rows)));
        return columns;
    }

    private static String widen(String a, String b) {
        if (a.isEmpty() || a.equals(b)) return b;
        if (b.isEmpty()) return a;
        if (List.of("INTEGER", "DECIMAL").containsAll(List.of(a, b))) return "DECIMAL";
        if (List.of("DATE", "DATETIME").containsAll(List.of(a, b))) return "DATETIME";
        return "STRING";
    }

    private static String guess(JsonNode value) {
        if (value.isNull()) return null;
        if (value.isIntegralNumber()) return "INTEGER";
        if (value.isNumber()) return "DECIMAL";
        if (value.isBoolean()) return "BOOLEAN";
        if (value.isArray()) return "ARRAY";
        if (value.isObject()) return "JSON";
        String text = value.asString("").trim();
        if (text.isEmpty()) return null;
        if (INTEGER.matcher(text).matches()) return "INTEGER";
        if (DECIMAL.matcher(text).matches()) return "DECIMAL";
        if (DATE.matcher(text).matches()) return "DATE";
        if (DATETIME.matcher(text).matches()) return "DATETIME";
        return text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false") ? "BOOLEAN" : "STRING";
    }
}
