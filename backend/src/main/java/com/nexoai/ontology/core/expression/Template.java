package com.nexoai.ontology.core.expression;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

/**
 * Text with formulas in {@code ${…}}, such as {@code "Order ${object.properties.no} is late"}. If a formula is
 * the whole text, its value keeps its type; {@code "${object.properties.amount}"} becomes a number.
 */
public final class Template {

    private Template() {}

    /** Replaces the formulas in all texts of a document. */
    public static JsonNode render(JsonNode template, JsonNode document) {
        if (template.isString()) return render(template.stringValue(), document);
        if (template.isArray()) {
            ArrayNode copy = Expression.JSON.arrayNode();
            template.forEach(element -> copy.add(render(element, document)));
            return copy;
        }
        if (!template.isObject()) return template;
        ObjectNode copy = Expression.JSON.objectNode();
        template.properties().forEach(e -> copy.set(e.getKey(), render(e.getValue(), document)));
        return copy;
    }

    private static JsonNode render(String template, JsonNode document) {
        StringBuilder result = new StringBuilder();
        JsonNode[] only = new JsonNode[1];
        int[] parts = {0};
        scan(template, literal -> {
            if (literal.isEmpty()) return;
            parts[0]++;
            result.append(literal);
        }, formula -> {
            parts[0]++;
            only[0] = Expression.parse(formula).evaluate(document);
            result.append(Expression.display(only[0]));
            if (result.length() > Expression.MAX_TEXT) throw new ExpressionException("The text becomes too long");
        });
        return parts[0] == 1 && only[0] != null ? only[0] : Expression.JSON.stringNode(result.toString());
    }

    /** Checks all formulas in a document without evaluating them. */
    public static void check(JsonNode template) {
        if (template.isString()) scan(template.stringValue(), literal -> { }, Expression::parse);
        else template.forEach(Template::check);
    }

    private static void scan(String template, Consumer<String> literal, Consumer<String> formula) {
        int position = 0;
        while (true) {
            int start = template.indexOf("${", position);
            if (start < 0) {
                literal.accept(template.substring(position));
                return;
            }
            literal.accept(template.substring(position, start));
            int end = end(template, start + 2);
            formula.accept(template.substring(start + 2, end));
            position = end + 1;
        }
    }

    /** Position of the closing brace; braces inside quotes do not count. */
    private static int end(String template, int from) {
        char quote = 0;
        for (int i = from; i < template.length(); i++) {
            char c = template.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '}') {
                return i;
            }
        }
        throw new ExpressionException("A formula has no closing brace: " + template.substring(from - 2, Math.min(template.length(), from + 30)));
    }
}
