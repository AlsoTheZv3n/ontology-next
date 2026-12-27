package com.nexoai.ontology.core.expression;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExpressionTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final JsonNode DOCUMENT = MAPPER.readTree("""
            {"object": {"id": "7", "properties": {"name": "Alpha AG", "revenue": 12500.50, "tags": ["a", "b"], "since": "2024-02-29",
             "scores": [1, 2, null, 4], "active": true, "nothing": null, "odd name": 5}}, "zero": 0}""");

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            "1 + 2 * 3                                        # 7",
            "(1 + 2) * 3                                      # 9",
            "10 - 2 - 3                                       # 5",
            "-2 * -3                                          # 6",
            "0.1 + 0.2                                        # 0.3",
            "7 % 3                                            # 1",
            "1 / 4                                            # 0.25",
            "2 < 3 && !(2 > 3)                                # true",
            "false || 1 == 1.0                                # true",
            "\"a\" < 'b'                                      # true",
            "object.properties.revenue > 10000                # true",
            "$.object.properties.revenue > 10000              # true",
            "object.properties['odd name']                    # 5",
            "object.properties.tags[1]                        # \"b\"",
            "object.properties.tags[9]                        # null",
            "object.missing.further                           # null",
            "object.missing > 5                               # false",
            "object.missing + 5                               # null",
            "object.missing == null                           # true",
            "object.properties.active ? \"yes\" : \"no\"      # \"yes\"",
            "'Name: ' + object.properties.name                # \"Name: Alpha AG\"",
            "contains(lower(object.properties.name), ' ag')   # true",
            "contains(object.properties.tags, 'a')            # true",
            "sum(object.properties.scores)                    # 7",
            "count(object.properties.scores)                  # 3",
            "avg(1, 2, 4)                                     # 2.333333333333333333333333333333333",
            "round(object.properties.revenue / 1000, 1)       # 12.5",
            "max('2024-01-01', '2025-01-01')                  # \"2025-01-01\"",
            "daysBetween('2024-02-28', '2024-03-01')          # 2",
            "addDays(object.properties.since, 366)            # \"2025-03-01\"",
            "year(object.properties.since)                    # 2024",
            "coalesce(object.properties.nothing, 'x')         # \"x\"",
            "isNull(object.properties.nothing)                # true",
            "length(object.properties.name)                   # 8",
            "substring('abcdef', 2, 3)                        # \"cde\"",
            "replace('a-b-c', '-', '+')                       # \"a+b+c\"",
            "join(object.properties.tags, ', ')               # \"a, b\"",
            "upper(object.missing)                            # null",
            "number('12.50') * 2                              # 25",
            "true ? false ? 1 : 2 : 3                         # 2"})
    void values(String formula, String expected) {
        assertThat(Expression.parse(formula).evaluate(DOCUMENT).toString()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "1 +", "(1", "1)", "a.", "a..b", "a[", "a[-1]", "foo(1)", "abs()", "abs(1, 2)", "'open", "1 2", "a = 1", "a && ", "1.2.3", "#", "a ? 1",
            "Runtime.getRuntime().exec('x')", "object.getClass()", "new String()", "import java.io.File"})
    void mistakes_are_found_when_saving(String formula) {
        assertThatThrownBy(() -> Expression.parse(formula)).isInstanceOf(ExpressionException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1 / 0", "1 / zero", "1 % zero", "'a' * 2", "'a' < 1", "1 && true", "abs('x')", "date > ", "year('soon')", "sum('a', 1)", "!5", "addDays('2024-01-01', 99999999999999)"})
    void impossible_operations_are_errors(String formula) {
        assertThatThrownBy(() -> Expression.parse(formula).evaluate(DOCUMENT)).isInstanceOf(ExpressionException.class);
    }

    @Test
    void test_accepts_only_truth_values() {
        assertThat(Expression.parse("object.missing").test(DOCUMENT)).isFalse();
        assertThatThrownBy(() -> Expression.parse("'text'").test(DOCUMENT)).hasMessageContaining("Expected true or false");
        assertThatThrownBy(() -> Expression.parse("1 + (2 * )")).hasMessageContaining("at character 10");
    }

    /** There are no loops; these are the ways to make a formula expensive anyway. */
    @Test
    @Timeout(5)
    void every_formula_ends_quickly_and_stays_small() {
        assertThatThrownBy(() -> Expression.parse("(".repeat(3_000) + "1" + ")".repeat(900))).hasMessageContaining("nested too deeply");
        assertThatThrownBy(() -> Expression.parse("-".repeat(3_000) + "1")).hasMessageContaining("nested too deeply");
        assertThatThrownBy(() -> Expression.parse("1+".repeat(5_000) + "1")).hasMessageContaining("longer than");
        String bomb = "'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'";
        for (int i = 0; i < 6; i++) bomb = "replace(" + bomb + ", 'a', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa')";
        String text = bomb;
        assertThatThrownBy(() -> Expression.parse(text).evaluate(DOCUMENT)).hasMessageContaining("too long");
        String power = "9999999999";
        for (int i = 0; i < 12; i++) power = "(" + power + "*" + power + ")";
        String huge = power;
        assertThatThrownBy(() -> Expression.parse(huge)).isInstanceOf(ExpressionException.class);
        var list = MAPPER.createObjectNode();
        var numbers = list.putArray("n");
        for (int i = 0; i < 3_000; i++) numbers.add(i);
        assertThatThrownBy(() -> Expression.parse("sum(n) + sum(n) + sum(n) + sum(n)").evaluate(list)).hasMessageContaining("too many steps");
        var extreme = MAPPER.readTree("{\"a\": 1e1000000000, \"b\": 1e-1000000000}");
        assertThatThrownBy(() -> Expression.parse("a + b").evaluate(extreme)).hasMessageContaining("too large");
    }

    @Test
    void random_input_never_leads_to_another_kind_of_error() {
        String[] parts = {"a", "object", ".", "[", "]", "(", ")", "1", "0", "'x'", "+", "-", "*", "/", "%", "&&", "||", "!", "==", "<", "?", ":", ",", "sum", "round", "replace", "date", "null", " ", "${", "}"};
        Random random = new Random(42);
        for (int i = 0; i < 20_000; i++) {
            StringBuilder formula = new StringBuilder();
            for (int j = random.nextInt(12); j >= 0; j--) formula.append(parts[random.nextInt(parts.length)]);
            try {
                Expression.parse(formula.toString()).evaluate(DOCUMENT);
            } catch (ExpressionException e) {
                // expected for most of them
            }
        }
    }

    @Test
    void templates() {
        assertThat(Template.render(MAPPER.readTree("{\"t\": \"${object.properties.name}: ${object.properties.revenue} CHF\", \"n\": \"${object.properties.revenue}\", \"l\": [\"${'}'}\", 5]}"), DOCUMENT)
                .toString()).isEqualTo("{\"t\":\"Alpha AG: 12500.50 CHF\",\"n\":12500.50,\"l\":[\"}\",5]}");
        assertThat(Template.render(MAPPER.readTree("\"${object.missing}\""), DOCUMENT).isNull()).isTrue();
        assertThat(Template.render(MAPPER.readTree("\"plain $ {x}\""), DOCUMENT).asString()).isEqualTo("plain $ {x}");
        assertThatThrownBy(() -> Template.check(MAPPER.readTree("[\"${1 +}\"]"))).isInstanceOf(ExpressionException.class);
        assertThatThrownBy(() -> Template.check(MAPPER.readTree("\"${open\""))).hasMessageContaining("closing brace");
    }
}
