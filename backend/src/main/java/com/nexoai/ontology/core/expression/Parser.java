package com.nexoai.ontology.core.expression;

import com.nexoai.ontology.core.expression.Expression.Arithmetic;
import com.nexoai.ontology.core.expression.Expression.Call;
import com.nexoai.ontology.core.expression.Expression.Compare;
import com.nexoai.ontology.core.expression.Expression.Conditional;
import com.nexoai.ontology.core.expression.Expression.CustomCall;
import com.nexoai.ontology.core.expression.Expression.Literal;
import com.nexoai.ontology.core.expression.Expression.Logic;
import com.nexoai.ontology.core.expression.Expression.Node;
import com.nexoai.ontology.core.expression.Expression.Not;
import com.nexoai.ontology.core.expression.Expression.Path;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.nexoai.ontology.core.expression.Expression.JSON;

/**
 * Recursive descent, from the weakest to the strongest operator:
 * {@code ? :}, {@code ||}, {@code &&}, comparison, {@code + -}, {@code * / %}, {@code ! -}.
 */
final class Parser {

    private static final int MAX_DEPTH = 60;

    private final String text;
    private int position;
    private int depth;

    private final Map<String, Expression.Custom> custom;
    private final Set<String> fields = new LinkedHashSet<>(), functions = new LinkedHashSet<>();

    Parser(String text, Map<String, Expression.Custom> custom) {
        this.text = text;
        this.custom = custom;
    }

    Set<String> fields() {
        return Set.copyOf(fields);
    }

    Set<String> functions() {
        return Set.copyOf(functions);
    }

    Node parse() {
        Node node = conditional();
        if (peek() != 0) throw error("Unexpected '" + text.charAt(position) + "'");
        return node;
    }

    private Node conditional() {
        if (++depth > MAX_DEPTH) throw error("The formula is nested too deeply");
        Node condition = or();
        if (accept("?")) {
            Node yes = conditional();
            expect(":");
            condition = new Conditional(condition, yes, conditional());
        }
        depth--;
        return condition;
    }

    private Node or() {
        Node left = and();
        while (accept("||")) left = new Logic(false, left, and());
        return left;
    }

    private Node and() {
        Node left = comparison();
        while (accept("&&")) left = new Logic(true, left, comparison());
        return left;
    }

    private Node comparison() {
        Node left = sum();
        for (String operator : List.of("==", "!=", "<=", ">=", "<", ">")) {
            if (accept(operator)) return new Compare(operator, left, sum());
        }
        return left;
    }

    private Node sum() {
        Node left = product();
        while (true) {
            if (accept("+")) left = new Arithmetic('+', left, product());
            else if (accept("-")) left = new Arithmetic('-', left, product());
            else return left;
        }
    }

    private Node product() {
        Node left = unary();
        while (true) {
            if (accept("*")) left = new Arithmetic('*', left, unary());
            else if (accept("/")) left = new Arithmetic('/', left, unary());
            else if (accept("%")) left = new Arithmetic('%', left, unary());
            else return left;
        }
    }

    private Node unary() {
        if (++depth > MAX_DEPTH) throw error("The formula is nested too deeply");
        Node node;
        if (peek() == '!' && !text.startsWith("!=", position)) {
            position++;
            node = new Not(unary());
        } else if (accept("-")) {
            node = new Arithmetic('-', new Literal(JSON.numberNode(0)), unary());
        } else {
            node = primary();
        }
        depth--;
        return node;
    }

    private Node primary() {
        char c = peek();
        if (c == '(') {
            position++;
            Node inner = conditional();
            expect(")");
            return inner;
        }
        if (c == '"' || c == '\'') return new Literal(JSON.stringNode(string(c)));
        if (c >= '0' && c <= '9') return new Literal(JSON.numberNode(numeral()));
        if (c == '$') {                                     // "$.a" is the same as "a"
            position++;
            if (position < text.length() && text.charAt(position) == '.') position++;
            else return path(new ArrayList<>());
        }
        if (!Character.isLetter(peek()) && peek() != '_') throw error(peek() == 0 ? "The formula ends too early" : "Unexpected '" + peek() + "'");
        int start = position;
        String name = name();
        if (peek() == '(') {
            position++;
            return call(name, start);
        }
        switch (name) {
            case "true" -> { return new Literal(JSON.booleanNode(true)); }
            case "false" -> { return new Literal(JSON.booleanNode(false)); }
            case "null" -> { return new Literal(JSON.nullNode()); }
            default -> { }
        }
        List<Object> parts = new ArrayList<>();
        parts.add(name);
        return path(parts);
    }

    private Node path(List<Object> parts) {
        while (position < text.length()) {
            char c = text.charAt(position);
            if (c == '.') {
                position++;
                if (position >= text.length() || !Character.isLetter(text.charAt(position)) && text.charAt(position) != '_') throw error("Expected a name after '.'");
                parts.add(name());
            } else if (c == '[') {
                position++;
                char next = peek();
                if (next == '"' || next == '\'') parts.add(string(next));
                else if (next >= '0' && next <= '9') parts.add(index());
                else throw error("Expected a position or a name in quotes");
                expect("]");
            } else {
                break;
            }
        }
        fields.add(!parts.isEmpty() && parts.getFirst() instanceof String field ? field : Expression.WHOLE_DOCUMENT);
        return new Path(List.copyOf(parts));
    }

    private Node call(String name, int start) {
        Functions.Definition definition = Functions.ALL.get(name);
        Expression.Custom own = custom.get(name);
        if (definition == null && own == null) {
            position = start;
            Set<String> available = new TreeSet<>(Functions.ALL.keySet());
            available.addAll(custom.keySet());
            throw error("There is no function " + name + ". Available are " + String.join(", ", available));
        }
        functions.add(name);
        List<Node> arguments = new ArrayList<>();
        if (!accept(")")) {
            do {
                arguments.add(conditional());
            } while (accept(","));
            expect(")");
        }
        if (definition == null) {
            if (arguments.size() != own.parameters().size()) {
                position = start;
                throw error(name + "() takes " + (own.parameters().isEmpty() ? "nothing" : String.join(", ", own.parameters())));
            }
            return new CustomCall(own, List.copyOf(arguments));
        }
        if (arguments.size() < definition.min() || arguments.size() > definition.max()) {
            position = start;
            throw error(name + "() takes " + definition.usage());
        }
        return new Call(name, definition.function(), List.copyOf(arguments));
    }

    private String name() {
        int start = position;
        while (position < text.length() && (Character.isLetterOrDigit(text.charAt(position)) || text.charAt(position) == '_')) position++;
        return text.substring(start, position);
    }

    private BigDecimal numeral() {
        int start = position;
        while (position < text.length() && (Character.isDigit(text.charAt(position)) || text.charAt(position) == '.')) position++;
        try {
            return new BigDecimal(text.substring(start, position));
        } catch (NumberFormatException e) {
            position = start;
            throw error("Not a number");
        }
    }

    private int index() {
        int start = position;
        while (position < text.length() && Character.isDigit(text.charAt(position)) && position - start < 9) position++;
        return Integer.parseInt(text.substring(start, position));
    }

    private String string(char quote) {
        StringBuilder value = new StringBuilder();
        int start = position++;
        while (position < text.length()) {
            char c = text.charAt(position++);
            if (c == quote) return value.toString();
            if (c == '\\' && position < text.length()) {
                char escaped = text.charAt(position++);
                value.append(switch (escaped) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    default -> escaped;
                });
            } else {
                value.append(c);
            }
        }
        position = start;
        throw error("The text has no closing quote");
    }

    /** Next character that is not a space, or 0 at the end. */
    private char peek() {
        while (position < text.length() && Character.isWhitespace(text.charAt(position))) position++;
        return position < text.length() ? text.charAt(position) : 0;
    }

    private boolean accept(String token) {
        peek();
        if (!text.startsWith(token, position)) return false;
        position += token.length();
        return true;
    }

    private void expect(String token) {
        if (!accept(token)) throw error("Expected '" + token + "'");
    }

    private ExpressionException error(String message) {
        return new ExpressionException(message + " (at character " + (Math.min(position, text.length()) + 1) + ")");
    }
}
