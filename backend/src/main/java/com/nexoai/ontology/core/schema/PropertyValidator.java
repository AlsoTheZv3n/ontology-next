package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.UnknownProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Decides whether properties fit an object type and brings them into their stored form. Every write
 * goes through here. Stored objects never contain null: a null in a change removes the property.
 */
public final class PropertyValidator {

    /** A value that is refused. */
    static final class InvalidValue extends RuntimeException {
        InvalidValue(String message) {
            super(message, null, false, false);
        }
    }

    /** {@code unknown} holds properties the type does not define, if the type quarantines them. */
    public record Result(ObjectNode properties, ObjectNode unknown, List<Violation> violations) {
        public boolean valid() {
            return violations.isEmpty();
        }
    }

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int MAX_DIGITS = 1_000;
    private static final int MAX_TEXT = 1_000_000;
    private static final DateTimeFormatter UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private PropertyValidator() {}

    /**
     * Applies {@code change} to {@code current} and checks the outcome. Properties that the change
     * does not mention are kept as they are, even if the type has changed since they were stored.
     *
     * @param lenient accept text for other types, as files and databases deliver it
     */
    public static Result apply(TypeDefinition type, ObjectNode current, JsonNode change, boolean lenient) {
        ObjectNode merged = current == null ? JSON.objectNode() : current.deepCopy();
        ObjectNode unknown = JSON.objectNode();
        List<Violation> violations = new ArrayList<>();
        if (change == null || !change.isObject()) {
            violations.add(new Violation("", "The properties have to be a JSON object"));
            return new Result(merged, unknown, violations);
        }
        for (Map.Entry<String, JsonNode> entry : change.properties()) {
            String name = entry.getKey();
            JsonNode value = entry.getValue();
            var property = type.property(name);
            if (property.isEmpty()) {
                if (value.isNull()) {
                    merged.remove(name);
                } else if (type.unknownProperties() == UnknownProperties.QUARANTINE) {
                    unknown.set(name, value);
                } else {
                    violations.add(new Violation(name, "is not a property of " + type.name()));
                }
                continue;
            }
            if (value.isNull() || (lenient && isBlankText(value) && property.get().dataType() != PropertyDataType.STRING)) {
                merged.remove(name);
                continue;
            }
            try {
                merged.set(name, convert(property.get(), value, lenient));
            } catch (InvalidValue e) {
                violations.add(new Violation(name, e.getMessage()));
            }
        }
        for (TypeDefinition.Property property : type.properties()) {
            if (merged.has(property.name())) continue;
            if (current == null && property.defaultValue() != null && !property.defaultValue().isBlank()) {
                try {
                    merged.set(property.name(), convert(property, JSON.stringNode(property.defaultValue()), true));
                    continue;
                } catch (InvalidValue e) {
                    violations.add(new Violation(property.name(), "has an invalid default value"));
                }
            }
            if (property.required() || property.primaryKey()) {
                boolean reported = violations.stream().anyMatch(v -> v.field().equals(property.name()));
                if (!reported) violations.add(new Violation(property.name(), "is required"));
            }
        }
        return new Result(merged, unknown, violations);
    }

    /** The stored form of a value, or {@link IllegalArgumentException} if it does not fit. */
    public static JsonNode toStored(TypeDefinition.Property property, JsonNode value) {
        try {
            return convert(property, value, true);
        } catch (InvalidValue e) {
            throw new IllegalArgumentException(property.name() + " " + e.getMessage());
        }
    }

    private static boolean isBlankText(JsonNode value) {
        return value.isString() && value.stringValue().isBlank();
    }

    static JsonNode convert(TypeDefinition.Property property, JsonNode value, boolean lenient) {
        return switch (property.dataType()) {
            case STRING -> text(value, lenient);
            case INTEGER -> integer(value, lenient);
            case FLOAT -> floating(value, lenient);
            case DECIMAL -> JSON.numberNode(bounded(decimal(value, true)));
            case BOOLEAN -> bool(value, lenient);
            case DATE -> date(value);
            case DATETIME -> dateTime(value, lenient);
            case ENUM -> enumValue(property, value);
            case GEO_POINT -> geoPoint(value);
            case CODED -> coded(value);
            case QUANTITY -> quantity(value);
            case JSON -> storable(value);
            case ARRAY -> {
                if (!value.isArray()) throw new InvalidValue("has to be a list");
                yield storable(value);
            }
        };
    }

    private static JsonNode text(JsonNode value, boolean lenient) {
        if (lenient && (value.isNumber() || value.isBoolean())) return JSON.stringNode(value.asString());
        if (!value.isString()) throw new InvalidValue("has to be text");
        return storable(value);
    }

    private static JsonNode integer(JsonNode value, boolean lenient) {
        BigDecimal number = bounded(decimal(value, lenient));
        try {
            BigInteger exact = number.toBigIntegerExact();
            return exact.bitLength() < 64 ? JSON.numberNode(exact.longValue()) : JSON.numberNode(exact);
        } catch (ArithmeticException e) {
            throw new InvalidValue("has to be a whole number");
        }
    }

    private static JsonNode floating(JsonNode value, boolean lenient) {
        double number = decimal(value, lenient).doubleValue();
        if (Double.isInfinite(number)) throw new InvalidValue("is too large");
        return JSON.numberNode(bounded(new BigDecimal(Double.toString(number))));
    }

    private static BigDecimal decimal(JsonNode value, boolean acceptText) {
        try {
            if (value.isNumber()) return new BigDecimal(value.asString());
            if (acceptText && value.isString() && value.stringValue().length() <= MAX_DIGITS) {
                return new BigDecimal(value.stringValue().trim());
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new InvalidValue("has to be a number");
    }

    /** PostgreSQL stores numbers exactly, but only up to a certain size. */
    private static BigDecimal bounded(BigDecimal number) {
        if (number.precision() > MAX_DIGITS || Math.abs((long) number.scale()) > MAX_DIGITS) {
            throw new InvalidValue("has too many digits");
        }
        return number.scale() < 0 ? number.setScale(0) : number;
    }

    private static JsonNode bool(JsonNode value, boolean lenient) {
        if (value.isBoolean()) return value;
        if (lenient) {
            switch (value.asString("").trim().toLowerCase(Locale.ROOT)) {
                case "true", "t", "yes", "y", "1" -> { return JSON.booleanNode(true); }
                case "false", "f", "no", "n", "0" -> { return JSON.booleanNode(false); }
                default -> { }
            }
        }
        throw new InvalidValue("has to be true or false");
    }

    private static JsonNode date(JsonNode value) {
        String text = requireText(value, "has to be a date like 2026-12-31");
        try {
            LocalDate date = LocalDate.parse(text.length() > 10 && text.charAt(10) == 'T' ? text.substring(0, 10) : text);
            return JSON.stringNode(inRange(date.getYear(), date.toString()));
        } catch (DateTimeException e) {
            throw new InvalidValue("has to be a date like 2026-12-31");
        }
    }

    private static JsonNode dateTime(JsonNode value, boolean lenient) {
        String hint = "has to be a point in time like 2026-12-31T08:30:00Z";
        String text = requireText(value, hint);
        try {
            Instant instant = OffsetDateTime.parse(text).toInstant();
            return JSON.stringNode(inRange(instant.atOffset(ZoneOffset.UTC).getYear(), UTC_MILLIS.format(instant)));
        } catch (DateTimeException e) {
            if (!lenient) throw new InvalidValue(hint);
        }
        try {   // without an offset: read as UTC
            LocalDateTime local = text.length() == 10 ? LocalDate.parse(text).atStartOfDay()
                    : LocalDateTime.parse(text.replace(' ', 'T'));
            return JSON.stringNode(inRange(local.getYear(), UTC_MILLIS.format(local.toInstant(ZoneOffset.UTC))));
        } catch (DateTimeException e) {
            throw new InvalidValue(hint);
        }
    }

    /** Four digits, so that text order is time order. */
    private static String inRange(int year, String text) {
        if (year < 0 || year > 9999) throw new InvalidValue("has to be between the years 0 and 9999");
        return text;
    }

    private static JsonNode enumValue(TypeDefinition.Property property, JsonNode value) {
        String text = requireText(value, "has to be text");
        if (!property.enumValues().contains(text)) {
            throw new InvalidValue("has to be one of " + String.join(", ", property.enumValues()));
        }
        return value;
    }

    private static JsonNode geoPoint(JsonNode value) {
        JsonNode lat = value.path("lat"), lon = value.path("lon");
        if (!value.isObject() || value.size() != 2 || !lat.isNumber() || !lon.isNumber()
                || Math.abs(lat.asDouble()) > 90 || Math.abs(lon.asDouble()) > 180) {
            throw new InvalidValue("has to be {\"lat\": -90…90, \"lon\": -180…180}");
        }
        return value;
    }

    private static JsonNode coded(JsonNode value) {
        ObjectNode coded = fields(value, Set.of("system", "code", "display"), "has to be {\"system\": …, \"code\": …, \"display\": …}");
        if (!coded.path("system").isString() || !coded.path("code").isString() || coded.has("display") && !coded.path("display").isString()) {
            throw new InvalidValue("needs system and code as text");
        }
        return coded;
    }

    private static JsonNode quantity(JsonNode value) {
        ObjectNode quantity = fields(value, Set.of("value", "unit", "code", "comparator"), "has to be {\"value\": …, \"unit\": …}");
        if (!quantity.path("value").isNumber() || !quantity.path("unit").isString()) throw new InvalidValue("needs a number as value, and a unit");
        if (quantity.has("code") && !quantity.path("code").isString()) throw new InvalidValue("code has to be a unit of UCUM");
        if (quantity.has("comparator") && !Set.of("<", "<=", ">=", ">").contains(quantity.path("comparator").asString(""))) {
            throw new InvalidValue("comparator has to be one of <, <=, >=, >");
        }
        return quantity;
    }

    private static ObjectNode fields(JsonNode value, Set<String> allowed, String message) {
        if (!value.isObject() || !allowed.containsAll(value.propertyNames())) throw new InvalidValue(message);
        return (ObjectNode) storable(value);
    }

    private static String requireText(JsonNode value, String message) {
        if (!value.isString()) throw new InvalidValue(message);
        return value.stringValue().trim();
    }

    /** Refuses what jsonb cannot hold: NUL characters, lone surrogates, huge numbers. */
    private static JsonNode storable(JsonNode value) {
        if (value.isString()) {
            checkText(value.stringValue());
            return value;
        }
        if (value.isNumber()) return JSON.numberNode(bounded(decimal(value, false)));
        if (value.isObject()) {
            ObjectNode copy = JSON.objectNode();
            value.properties().forEach(e -> {
                checkText(e.getKey());
                copy.set(e.getKey(), storable(e.getValue()));
            });
            return copy;
        }
        if (value.isArray()) {
            ArrayNode copy = JSON.arrayNode();
            value.forEach(element -> copy.add(storable(element)));
            return copy;
        }
        return value;
    }

    private static void checkText(String text) {
        if (text.length() > MAX_TEXT) throw new InvalidValue("is longer than " + MAX_TEXT + " characters");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1));
            if (c == 0 || (Character.isSurrogate(c) && !pair)) {
                throw new InvalidValue("contains characters that cannot be stored");
            }
            if (pair) i++;
        }
    }
}
