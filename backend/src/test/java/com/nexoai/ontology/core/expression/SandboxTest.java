package com.nexoai.ontology.core.expression;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.asm.ClassReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a formula can reach. Files, the network, processes and classes are not among it. */
class SandboxTest {

    /** Everything that the code behind formulas may use. Whoever adds something here has to be sure that it opens nothing. */
    private static final Pattern ALLOWED = Pattern.compile("com/nexoai/ontology/core/(expression/|exception/(ErrorCode|OntologyException))"
            + ".*|tools/jackson/databind/(JsonNode|node/\\w+)|java/math/\\w+|java/time/.*"
            + "|java/util/([\\w$]+|function/\\w+|stream/(\\w*Stream|Collectors?))|java/lang/(Object|String|StringBuilder|CharSequence|Character|Integer|Long|Math|Boolean|Record|Enum|Iterable|Number|Throwable|MatchException"
            + "|ArithmeticException|NumberFormatException|IllegalArgumentException|IllegalStateException|RuntimeException|NoSuchFieldError|IncompatibleClassChangeError|runtime/ObjectMethods|invoke/(LambdaMetafactory|StringConcatFactory|MethodHandles\\$?\\w*|MethodHandle|MethodType|CallSite|TypeDescriptor|VarHandle|ConstantBootstraps))");
    private static final Pattern FORBIDDEN_UTIL = Pattern.compile("java/util/(Scanner|Formatter|Properties|ServiceLoader|Timer|TimerTask|ResourceBundle)|java/time/.*(File|Path).*");

    /** The bytecode of the package names every class that it can touch. */
    @Test
    void the_code_behind_formulas_cannot_open_a_file_or_a_connection() throws IOException {
        Set<String> used = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("target/classes/com/nexoai/ontology/core/expression"))) {
            List<Path> classes = files.filter(f -> f.toString().endsWith(".class")).toList();
            assertThat(classes).hasSizeGreaterThan(10);
            for (Path file : classes) used.addAll(references(Files.readAllBytes(file)));
        }
        assertThat(used).contains("java/math/BigDecimal");
        assertThat(used).allMatch(name -> ALLOWED.matcher(name).matches() && !FORBIDDEN_UTIL.matcher(name).matches());
        // The check itself works
        assertThat(references(Files.readAllBytes(Path.of("target/test-classes/com/nexoai/ontology/core/expression/SandboxTest.class")))).contains("java/nio/file/Files");
    }

    private static Set<String> references(byte[] bytecode) {
        ClassReader reader = new ClassReader(bytecode);
        Set<String> names = new TreeSet<>();
        char[] buffer = new char[reader.getMaxStringLength()];
        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset == 0) continue;
            int tag = reader.readByte(offset - 1);
            if (tag == 7) add(names, reader.readUTF8(offset, buffer));                                    // a class
            if (tag == 12) add(names, reader.readUTF8(offset + 2, buffer));                               // the types of a method or a field
        }
        return names;
    }

    private static void add(Set<String> names, String text) {
        if (!text.contains(";") && !text.startsWith("(") && !text.startsWith("[")) {
            if (text.contains("/")) names.add(text);
            return;
        }
        for (Matcher m = Pattern.compile("L([\\w/$]+);").matcher(text); m.find(); ) {
            // Records pass their class to the code that Java makes for equals and toString. To call something on it, it would have to be named as a class
            if (!m.group(1).equals("java/lang/Class")) names.add(m.group(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"open(\"/etc/passwd\")", "readFile(\"/etc/passwd\")", "fetch(\"http://example.com\")", "java.io.File(\"x\")", "Packages.java.lang.Runtime.getRuntime()", "new java.net.URL(\"http://x\")",
            "eval(\"1\")", "import(\"fs\")", "require(\"fs\")", "T(java.lang.Runtime)", "\"a\".getClass()", "this.constructor(\"return 1\")()", "a.b()", "while (true) {}", "x => x(x)", "function f() { return f() }", "a = 1"})
    void attempts_to_get_out_are_no_formulas(String formula) {
        assertThatThrownBy(() -> Expression.parse(formula)).isInstanceOf(ExpressionException.class);
    }

    /** Fields with these names are fields of the document, which has none of them. */
    @Test
    void names_lead_nowhere_but_into_the_document() {
        for (String path : List.of("java.lang.Runtime", "class", "a.class.classLoader", "__proto__.constructor", "$.getClass")) {
            assertThat(Expression.parse(path).evaluate(JsonMapper.builder().build().readTree("{\"a\": 1}")).isNull()).as(path).isTrue();
        }
    }

    /** The complete list. A new function has to be looked at with the question what it can reach. */
    @Test
    void there_are_no_other_functions() {
        assertThat(Functions.ALL.keySet()).containsExactlyInAnyOrder("abs", "addDays", "avg", "ceil", "coalesce", "concat", "contains", "count", "daysBetween", "endsWith", "first", "floor", "isNull", "join", "length", "lower", "max",
                "min", "month", "now", "number", "replace", "round", "startsWith", "substring", "sum", "text", "today", "trim", "upper", "year");
    }

    @Test
    @Timeout(5)
    void functions_of_a_workspace_share_the_limits_of_the_formula_that_calls_them() {
        String large = "concat(" + "a, ".repeat(49) + "a)";
        Expression.Custom twenty = new Expression.Custom("twenty", List.of("a"), Expression.parse(large));
        Expression nested = Expression.parse("twenty(twenty(twenty(twenty(\"xxxxxxxxxx\"))))", Map.of("twenty", twenty));
        assertThatThrownBy(() -> nested.evaluate(JsonMapper.builder().build().createObjectNode())).hasMessageContaining("longer than");
        String many = "twenty(1)" + " + twenty(1)".repeat(200);
        assertThatThrownBy(() -> Expression.parse(many, Map.of("twenty", twenty)).evaluate(JsonMapper.builder().build().createObjectNode())).hasMessageContaining("too many steps");
        assertThatThrownBy(() -> Expression.parse("twenty()", Map.of("twenty", twenty))).hasMessageContaining("twenty() takes a");
        assertThat(Expression.parse("twenty(x.y) + z", Map.of("twenty", twenty)).fields()).containsExactlyInAnyOrder("x", "z");
    }
}
