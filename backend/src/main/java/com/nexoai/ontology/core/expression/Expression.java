package com.nexoai.ontology.core.expression;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BinaryOperator;

/**
 * A formula over a JSON document, for conditions, computed values and text templates:
 * {@code object.properties.revenue > 10000 && contains(lower(object.properties.name), "ag")}.
 *
 * The language has no loops, no assignments and no way to call anything but the functions in
 * {@link Functions}. Together with the limits on length, depth, steps and size of values, every formula
 * ends quickly and touches nothing outside its document. See docs/adr/0003-expressions.md.
 */
public final class Expression {

    /** Stands for a formula that does not name the field it reads, in {@link #fields}. */
    public static final String WHOLE_DOCUMENT = "$";
    static final int MAX_LENGTH = 4_000;
    static final int MAX_STEPS = 10_000;
    static final int MAX_TEXT = 100_000;
    static final MathContext MATH = MathContext.DECIMAL128;
    static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    /** State of one evaluation. */
    static final class Run {
        final JsonNode root;
        /** Shared with the formulas of functions that are called. */
        private final int[] steps;

        Run(JsonNode root) {
            this(root, new int[1]);
        }

        private Run(JsonNode root, int[] steps) {
            this.root = root;
            this.steps = steps;
        }

        Run with(JsonNode document) {
            return new Run(document, steps);
        }

        void step(int cost) {
            steps[0] += cost;
            if (steps[0] > MAX_STEPS) throw new ExpressionException("The formula takes too many steps");
        }
    }

    interface Node {
        JsonNode eval(Run run);
    }

    /** A function that a workspace defined: a formula over its parameters. It can call built-in functions only, so it cannot call itself. */
    public record Custom(String name, List<String> parameters, Expression body) {}

    private final String text;
    private final Node node;
    private final Set<String> fields, functions;

    private Expression(String text, Parser parser) {
        this.text = text;
        this.node = parser.parse();
        this.fields = parser.fields();
        this.functions = parser.functions();
    }

    /** @throws ExpressionException with a message that names the position of the mistake */
    public static Expression parse(String text) {
        return parse(text, Map.of());
    }

    /** @param custom functions of the workspace by their name, which the formula can call besides the built-in ones */
    public static Expression parse(String text, Map<String, Custom> custom) {
        if (text == null || text.isBlank()) throw new ExpressionException("The formula is empty");
        if (text.length() > MAX_LENGTH) throw new ExpressionException("The formula is longer than " + MAX_LENGTH + " characters");
        return new Expression(text, new Parser(text, custom));
    }

    /** Names of the fields of the document that the formula reads. */
    public Set<String> fields() {
        return fields;
    }

    /** Names of the functions that the formula calls. */
    public Set<String> functions() {
        return functions;
    }

    public static boolean isBuiltIn(String function) {
        return Functions.ALL.containsKey(function);
    }

    /** The value; JSON null if a field on the way does not exist. */
    public JsonNode evaluate(JsonNode document) {
        return node.eval(new Run(document));
    }

    /** Whether the value is true. Null counts as false; any other value than true or false is an error. */
    public boolean test(JsonNode document) {
        return truth(evaluate(document));
    }

    @Override
    public String toString() {
        return text;
    }

    // Values ---------------------------------------------------------------------------------------

    static boolean truth(JsonNode value) {
        if (value.isNull()) return false;
        if (value.isBoolean()) return value.booleanValue();
        throw new ExpressionException("Expected true or false but got " + describe(value));
    }

    static BigDecimal number(JsonNode value) {
        if (value.isNumber()) return value.decimalValue();
        throw new ExpressionException("Expected a number but got " + describe(value));
    }

    static JsonNode number(BigDecimal value) {
        BigDecimal rounded = value.round(MATH);
        BigDecimal plain = rounded.stripTrailingZeros();
        return JSON.numberNode(plain.scale() < 0 && plain.precision() - plain.scale() < 1_000 ? plain.setScale(0) : plain);
    }

    static String text(JsonNode value) {
        if (value.isString()) return value.stringValue();
        throw new ExpressionException("Expected text but got " + describe(value));
    }

    static JsonNode text(String value) {
        if (value.length() > MAX_TEXT) throw new ExpressionException("The text becomes longer than " + MAX_TEXT + " characters");
        return JSON.stringNode(value);
    }

    /** How a value appears in the middle of a text. */
    static String display(JsonNode value) {
        if (value.isNull()) return "";
        if (value.isNumber()) return value.decimalValue().toPlainString();
        return value.isValueNode() ? value.asString() : value.toString();
    }

    static String describe(JsonNode value) {
        String shown = value.toString();
        return shown.length() > 40 ? shown.substring(0, 40) + "…" : shown;
    }

    static boolean same(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        return Objects.equals(a, b);
    }

    /** Numbers by size, texts (and with them ISO dates) by characters. */
    static int compare(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue());
        if (a.isString() && b.isString()) return a.stringValue().compareTo(b.stringValue());
        throw new ExpressionException("Cannot compare " + describe(a) + " with " + describe(b));
    }

    // Nodes ----------------------------------------------------------------------------------------

    record Literal(JsonNode value) implements Node {
        @Override
        public JsonNode eval(Run run) {
            return value;
        }
    }

    /** A path such as {@code object.properties.tags[0]}; a missing part gives null. */
    record Path(List<Object> parts) implements Node {
        @Override
        public JsonNode eval(Run run) {
            JsonNode node = run.root;
            for (Object part : parts) {
                run.step(1);
                node = part instanceof Integer index ? node.get(index) : node.get((String) part);
                if (node == null || node.isNull()) return JSON.nullNode();
            }
            return node;
        }
    }

    record Logic(boolean and, Node left, Node right) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(1);
            boolean first = truth(left.eval(run));
            return JSON.booleanNode(and ? first && truth(right.eval(run)) : first || truth(right.eval(run)));
        }
    }

    record Not(Node operand) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(1);
            return JSON.booleanNode(!truth(operand.eval(run)));
        }
    }

    record Compare(String operator, Node left, Node right) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(1);
            JsonNode a = left.eval(run), b = right.eval(run);
            boolean result = switch (operator) {
                case "==" -> same(a, b);
                case "!=" -> !same(a, b);
                // An unknown value is neither smaller nor larger
                default -> !a.isNull() && !b.isNull() && ordered(compare(a, b));
            };
            return JSON.booleanNode(result);
        }

        private boolean ordered(int order) {
            return switch (operator) {
                case "<" -> order < 0;
                case "<=" -> order <= 0;
                case ">" -> order > 0;
                default -> order >= 0;
            };
        }
    }

    record Arithmetic(char operator, Node left, Node right) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(1);
            JsonNode a = left.eval(run), b = right.eval(run);
            if (operator == '+' && (a.isString() || b.isString())) return text(display(a) + display(b));
            if (a.isNull() || b.isNull()) return JSON.nullNode();
            BinaryOperator<BigDecimal> function = switch (operator) {
                case '+' -> BigDecimal::add;
                case '-' -> BigDecimal::subtract;
                case '*' -> BigDecimal::multiply;
                case '/' -> (x, y) -> x.divide(nonZero(y), MATH);
                default -> (x, y) -> x.remainder(nonZero(y), MATH);
            };
            try {
                return number(function.apply(bounded(a), bounded(b)));
            } catch (ArithmeticException e) {
                throw new ExpressionException("The result is too large");
            }
        }

        private static BigDecimal bounded(JsonNode value) {
            BigDecimal number = number(value).round(MATH);
            if (Math.abs((long) number.scale()) > 6_000) throw new ExpressionException("The number " + describe(value) + " is too large");
            return number;
        }

        private static BigDecimal nonZero(BigDecimal divisor) {
            if (divisor.signum() == 0) throw new ExpressionException("Division by zero");
            return divisor;
        }
    }

    record Conditional(Node condition, Node yes, Node no) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(1);
            return truth(condition.eval(run)) ? yes.eval(run) : no.eval(run);
        }
    }

    record CustomCall(Custom custom, List<Node> arguments) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(5);
            ObjectNode document = JSON.objectNode();
            for (int i = 0; i < arguments.size(); i++) document.set(custom.parameters().get(i), arguments.get(i).eval(run));
            try {
                return custom.body().node.eval(run.with(document));
            } catch (ExpressionException e) {
                throw new ExpressionException(custom.name() + "(): " + e.getMessage());
            }
        }
    }

    record Call(String name, Functions.Function function, List<Node> arguments) implements Node {
        @Override
        public JsonNode eval(Run run) {
            run.step(5);
            List<JsonNode> values = new ArrayList<>(arguments.size());
            for (Node argument : arguments) {
                JsonNode value = argument.eval(run);
                run.step(value.size());
                values.add(value);
            }
            try {
                return function.apply(values);
            } catch (ExpressionException e) {
                throw new ExpressionException(name + "(): " + e.getMessage());
            }
        }
    }
}
