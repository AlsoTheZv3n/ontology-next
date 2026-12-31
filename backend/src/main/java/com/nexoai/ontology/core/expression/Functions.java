package com.nexoai.ontology.core.expression;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import static com.nexoai.ontology.core.expression.Expression.JSON;
import static com.nexoai.ontology.core.expression.Expression.MATH;
import static com.nexoai.ontology.core.expression.Expression.compare;
import static com.nexoai.ontology.core.expression.Expression.display;
import static com.nexoai.ontology.core.expression.Expression.number;
import static com.nexoai.ontology.core.expression.Expression.same;
import static com.nexoai.ontology.core.expression.Expression.text;

/** All functions that a formula can call. If the first argument is null, most of them give null. */
final class Functions {

    @FunctionalInterface
    interface Function {
        JsonNode apply(List<JsonNode> arguments);
    }

    record Definition(int min, int max, String usage, Function function) {}

    private static final int MANY = 50;
    static final Map<String, Definition> ALL = new TreeMap<>();

    private Functions() {}

    static {
        // Numbers
        define("abs", 1, 1, "a number", a -> number(number(a.getFirst()).abs()));
        define("round", 1, 2, "a number and the number of digits", a -> number(number(a.getFirst()).setScale(digits(a), RoundingMode.HALF_UP)));
        define("floor", 1, 1, "a number", a -> number(number(a.getFirst()).setScale(0, RoundingMode.FLOOR)));
        define("ceil", 1, 1, "a number", a -> number(number(a.getFirst()).setScale(0, RoundingMode.CEILING)));
        define("number", 1, 1, "a text or a number", a -> {
            if (a.getFirst().isNumber()) return a.getFirst();
            String plain = text(a.getFirst()).trim();
            if (!plain.matches("[+-]?\\d{1,100}(\\.\\d{1,100})?")) throw new ExpressionException("'" + plain + "' is not a number");
            return number(new BigDecimal(plain));
        });
        // Lists; null entries do not count
        define("count", 1, 1, "a list", a -> JSON.numberNode(values(a).size()));
        define("sum", 1, MANY, "a list or several numbers", a -> number(sum(values(a))));
        define("avg", 1, MANY, "a list or several numbers", a -> {
            List<JsonNode> values = values(a);
            return values.isEmpty() ? JSON.nullNode() : number(sum(values).divide(BigDecimal.valueOf(values.size()), MATH));
        });
        define("min", 1, MANY, "a list or several values", a -> values(a).stream().min(Expression::compare).orElse(JSON.nullNode()));
        define("max", 1, MANY, "a list or several values", a -> values(a).stream().max(Expression::compare).orElse(JSON.nullNode()));
        define("first", 1, 1, "a list", a -> values(a).stream().findFirst().orElse(JSON.nullNode()));
        define("join", 2, 2, "a list and a separator", a -> text(String.join(text(a.get(1)), values(a.subList(0, 1)).stream().map(Expression::display).toList())));
        // Text
        define("text", 1, 1, "a value", a -> text(display(a.getFirst())));
        define("length", 1, 1, "a text or a list", a -> JSON.numberNode(a.getFirst().isArray() ? a.getFirst().size() : text(a.getFirst()).length()));
        define("lower", 1, 1, "a text", a -> text(text(a.getFirst()).toLowerCase(Locale.ROOT)));
        define("upper", 1, 1, "a text", a -> text(text(a.getFirst()).toUpperCase(Locale.ROOT)));
        define("trim", 1, 1, "a text", a -> text(text(a.getFirst()).trim()));
        define("concat", 1, MANY, "values", a -> {
            StringBuilder all = new StringBuilder();
            for (JsonNode value : a) all.append(text(text(display(value))));
            return text(all.toString());
        });
        define("contains", 2, 2, "a text and a part of it, or a list and a value", a -> {
            JsonNode in = a.get(0), what = a.get(1);
            return JSON.booleanNode(in.isArray() ? in.valueStream().anyMatch(v -> same(v, what)) : text(in).contains(text(what)));
        });
        define("startsWith", 2, 2, "a text and its beginning", a -> JSON.booleanNode(text(a.get(0)).startsWith(text(a.get(1)))));
        define("endsWith", 2, 2, "a text and its end", a -> JSON.booleanNode(text(a.get(0)).endsWith(text(a.get(1)))));
        define("replace", 3, 3, "a text, a part and its replacement", a -> {
            String in = text(a.get(0)), part = text(a.get(1)), by = text(a.get(2));
            if (part.isEmpty()) return a.get(0);
            if (in.length() + (long) in.length() / part.length() * by.length() > Expression.MAX_TEXT) throw new ExpressionException("The text becomes too long");
            return text(in.replace(part, by));
        });
        define("substring", 2, 3, "a text, a start and a length", a -> {
            String in = text(a.getFirst());
            int start = Math.clamp(number(a.get(1)).longValue(), 0, in.length());
            int length = a.size() < 3 ? in.length() : Math.clamp(number(a.get(2)).longValue(), 0, in.length());
            return text(in.substring(start, Math.min(in.length(), start + length)));
        });
        // Dates as ISO text
        define("now", 0, 0, "nothing", a -> text(Clock.systemUTC().instant().truncatedTo(ChronoUnit.MILLIS).toString()));
        define("today", 0, 0, "nothing", a -> text(LocalDate.now(ZoneOffset.UTC).toString()));
        define("year", 1, 1, "a date", a -> JSON.numberNode(date(a.getFirst()).getYear()));
        define("month", 1, 1, "a date", a -> JSON.numberNode(date(a.getFirst()).getMonthValue()));
        define("daysBetween", 2, 2, "two dates", a -> a.get(1).isNull() ? JSON.nullNode() : JSON.numberNode(ChronoUnit.DAYS.between(date(a.get(0)), date(a.get(1)))));
        define("addDays", 2, 2, "a date and a number of days", a -> {
            try {
                return text(date(a.get(0)).plusDays(number(a.get(1)).longValue()).toString());
            } catch (DateTimeException | ArithmeticException e) {
                throw new ExpressionException("The date is out of range");
            }
        });
        // Missing values
        ALL.put("coalesce", new Definition(1, MANY, "values; the first one that is not null counts", a ->
                a.stream().filter(v -> !v.isNull()).findFirst().orElse(JSON.nullNode())));
        ALL.put("isNull", new Definition(1, 1, "a value", a -> JSON.booleanNode(a.getFirst().isNull())));
    }

    private static void define(String name, int min, int max, String usage, Function function) {
        Predicate<List<JsonNode>> unknown = a -> !a.isEmpty() && a.getFirst().isNull() && (max == 1 || max == 2 || max == 3);
        ALL.put(name, new Definition(min, max, usage, a -> unknown.test(a) ? JSON.nullNode() : function.apply(a)));
    }

    /** The elements of a list, or the arguments themselves. */
    private static List<JsonNode> values(List<JsonNode> arguments) {
        var values = arguments.size() == 1 && arguments.getFirst() instanceof ArrayNode list ? list.valueStream() : arguments.stream();
        return values.filter(v -> !v.isNull()).toList();
    }

    private static BigDecimal sum(List<JsonNode> values) {
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode value : values) sum = sum.add(number(value), MATH);
        return sum;
    }

    private static int digits(List<JsonNode> arguments) {
        return arguments.size() < 2 ? 0 : Math.clamp(number(arguments.get(1)).longValue(), 0, 30);
    }

    private static LocalDate date(JsonNode value) {
        String text = text(value);
        try {
            return text.length() == 10 ? LocalDate.parse(text) : OffsetDateTime.parse(text).atZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        } catch (DateTimeException e) {
            throw new ExpressionException("'" + text + "' is not a date like 2026-12-31");
        }
    }
}
