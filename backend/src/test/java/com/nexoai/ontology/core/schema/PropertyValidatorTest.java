package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.UnknownProperties;
import com.nexoai.ontology.core.schema.TypeDefinition.Property;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

class PropertyValidatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /** One property per data type, named like it. */
    private static TypeDefinition everyType(UnknownProperties unknown) {
        return type(unknown, Arrays.stream(PropertyDataType.values()).map(t -> property(t.name(), t, false)).toArray(Property[]::new));
    }

    private static TypeDefinition type(UnknownProperties unknown, Property... properties) {
        return new TypeDefinition(UUID.randomUUID(), "Thing", "Thing", null, unknown, 1, List.of(properties), null, null);
    }

    private static Property property(String name, PropertyDataType type, boolean required) {
        return new Property(name, name, type, false, required, null, type == PropertyDataType.ENUM ? List.of("A", "B") : List.of(), null, null, null, null);
    }

    private static PropertyValidator.Result apply(TypeDefinition type, String current, String change, boolean lenient) {
        return PropertyValidator.apply(type, current == null ? null : (ObjectNode) JSON.readTree(current), JSON.readTree(change), lenient);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "STRING|\"x\"|\"x\"", "INTEGER|5|5", "INTEGER|5.0|5", "INTEGER|12345678901234567890|12345678901234567890",
            "FLOAT|1.5|1.5", "DECIMAL|12.30|12.30", "DECIMAL|\"0.10\"|0.10", "DECIMAL|1e3|1000",
            "DECIMAL|123456789012345678.123456789|123456789012345678.123456789",
            "BOOLEAN|true|true", "DATE|\"2026-02-28\"|\"2026-02-28\"",
            "DATETIME|\"2026-01-01T01:30:00+02:00\"|\"2025-12-31T23:30:00.000Z\"", "ENUM|\"A\"|\"A\"",
            "GEO_POINT|{\"lat\":47.1,\"lon\":8.5}|{\"lat\":47.1,\"lon\":8.5}", "ARRAY|[1,\"a\"]|[1,\"a\"]", "JSON|{\"a\":[1]}|{\"a\":[1]}"})
    void accepts_and_normalises(String type, String input, String stored) {
        var result = apply(everyType(UnknownProperties.REJECT), null, "{\"" + type + "\":" + input + "}", false);
        assertThat(result.violations()).isEmpty();
        assertThat(result.properties().get(type).toString()).isEqualTo(stored);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "STRING|5", "INTEGER|\"5\"", "INTEGER|1.5", "INTEGER|1e2000", "FLOAT|\"1.5\"", "FLOAT|1e400", "DECIMAL|\"abc\"",
            "BOOLEAN|\"true\"", "BOOLEAN|1", "DATE|\"2026-02-30\"", "DATE|\"28.02.2026\"", "DATETIME|\"2026-01-01\"",
            "DATETIME|\"2026-01-01T00:00:00\"", "ENUM|\"C\"", "GEO_POINT|{\"lat\":95,\"lon\":0}", "GEO_POINT|[1,2]",
            "ARRAY|{}", "STRING|\"a\\u0000b\"", "STRING|\"\\ud800\"", "JSON|{\"a\":\"\\u0000\"}"})
    void refuses(String type, String input) {
        var result = apply(everyType(UnknownProperties.REJECT), null, "{\"" + type + "\":" + input + "}", false);
        assertThat(result.violations()).singleElement().satisfies(v -> assertThat(v.field()).isEqualTo(type));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "INTEGER|\" 42 \"|42", "FLOAT|\"1.5\"|1.5", "BOOLEAN|\"Yes\"|true", "BOOLEAN|0|false", "STRING|42|\"42\"",
            "DATETIME|\"2026-01-01\"|\"2026-01-01T00:00:00.000Z\"", "DATETIME|\"2026-01-01 08:30:00\"|\"2026-01-01T08:30:00.000Z\"",
            "DATE|\"2026-01-01T00:00:00Z\"|\"2026-01-01\""})
    void sources_may_deliver_text(String type, String input, String stored) {
        var result = apply(everyType(UnknownProperties.REJECT), null, "{\"" + type + "\":" + input + "}", true);
        assertThat(result.properties().get(type).toString()).isEqualTo(stored);
    }

    @Test
    void a_change_is_partial_and_null_removes() {
        TypeDefinition type = type(UnknownProperties.REJECT, property("a", PropertyDataType.STRING, false),
                property("b", PropertyDataType.STRING, false), property("must", PropertyDataType.STRING, true));
        var result = apply(type, "{\"a\":\"1\",\"b\":\"2\",\"must\":\"3\"}", "{\"a\":null}", false);
        assertThat(result.properties().toString()).isEqualTo("{\"b\":\"2\",\"must\":\"3\"}");
        assertThat(apply(type, "{\"must\":\"3\"}", "{\"must\":null}", false).violations())
                .containsExactly(new Violation("must", "is required"));
    }

    @Test
    void defaults_apply_to_new_objects_only() {
        TypeDefinition type = type(UnknownProperties.REJECT, new Property("n", "n", PropertyDataType.INTEGER, false, true, "7", List.of(), null, null, null, null));
        assertThat(apply(type, null, "{}", false).properties().get("n").intValue()).isEqualTo(7);
        assertThat(apply(type, "{}", "{}", false).valid()).isFalse();
    }

    @Test
    void unknown_properties_are_refused_or_set_aside() {
        assertThat(apply(everyType(UnknownProperties.REJECT), null, "{\"x\":1}", false).violations())
                .containsExactly(new Violation("x", "is not a property of Thing"));
        var quarantined = apply(everyType(UnknownProperties.QUARANTINE), null, "{\"x\":1,\"STRING\":\"s\"}", false);
        assertThat(quarantined.valid()).isTrue();
        assertThat(quarantined.properties().toString()).isEqualTo("{\"STRING\":\"s\"}");
        assertThat(quarantined.unknown().toString()).isEqualTo("{\"x\":1}");
    }

    /** Whatever is thrown at it, an accepted object fits its type: accepting it again changes nothing. */
    @RepeatedTest(2_000)
    void arbitrary_json_never_yields_an_object_that_violates_its_type() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        TypeDefinition type = everyType(random.nextBoolean() ? UnknownProperties.REJECT : UnknownProperties.QUARANTINE);
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        for (Property p : type.properties()) {
            if (random.nextInt(3) > 0) input.set(p.name(), arbitrary(random, 3));
        }
        if (random.nextInt(4) == 0) input.set("unknown", arbitrary(random, 1));
        var result = PropertyValidator.apply(type, null, input, random.nextBoolean());
        if (!result.valid()) return;
        ObjectNode stored = (ObjectNode) JSON.readTree(result.properties().toString());
        assertThat(stored.propertyNames()).allMatch(name -> type.property(name).isPresent());
        assertThat(stored.valueStream()).noneMatch(JsonNode::isNull);
        var again = PropertyValidator.apply(type, null, stored, false);
        assertThat(again.violations()).isEmpty();
        assertThat(JSON.readTree(again.properties().toString())).isEqualTo(stored);
    }

    private static JsonNode arbitrary(ThreadLocalRandom random, int depth) {
        String[] texts = {"", " ", "A", "abc", "1", "-1.50", "true", "2026-01-31", "2026-01-31T10:00:00Z", "\u0000", "\ud800",
                "\ud83d\ude00", "1e5", "0x10", "NaN", "{\"$gt\":1}"};
        String[] numbers = {"0", "-1", "1.10", "1e30", "1E-7", "99999999999999999999", "1e400", "-0.0", "3.0"};
        return switch (random.nextInt(depth > 0 ? 7 : 4)) {
            case 0 -> JsonNodeFactory.instance.stringNode(texts[random.nextInt(texts.length)]);
            case 1 -> JSON.readTree(numbers[random.nextInt(numbers.length)]);
            case 2 -> JsonNodeFactory.instance.booleanNode(random.nextBoolean());
            case 3 -> JsonNodeFactory.instance.nullNode();
            case 4 -> {
                ArrayNode array = JsonNodeFactory.instance.arrayNode();
                for (int i = random.nextInt(3); i > 0; i--) array.add(arbitrary(random, depth - 1));
                yield array;
            }
            case 5 -> {
                ObjectNode object = JsonNodeFactory.instance.objectNode();
                for (int i = random.nextInt(3); i > 0; i--) object.set(texts[random.nextInt(texts.length)], arbitrary(random, depth - 1));
                yield object;
            }
            default -> JsonNodeFactory.instance.objectNode().put("lat", random.nextDouble(-100, 100)).put("lon", random.nextDouble(-200, 200));
        };
    }
}
