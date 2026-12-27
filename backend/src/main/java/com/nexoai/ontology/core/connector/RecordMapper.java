package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns source records into properties. A mapped column fills its property. A column without mapping
 * fills the property of the same name, if the type has one. All others are ignored and reported.
 */
@Component
@RequiredArgsConstructor
public class RecordMapper {

    public record Mapped(ObjectNode properties, List<Violation> violations) {}

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final ObjectMapper mapper;

    public Mapped map(ObjectNode fields, Map<String, ColumnMapping> columns, TypeDefinition type) {
        ObjectNode properties = JSON.objectNode();
        List<Violation> violations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> field : fields.properties()) {
            if (!columns.containsKey(field.getKey()) && type.property(field.getKey()).isPresent()) {
                properties.set(field.getKey(), field.getValue());
            }
        }
        columns.forEach((column, mapping) -> {
            JsonNode value = SourceRow.value(fields, column);
            try {
                properties.set(mapping.property(), value == null ? JSON.nullNode() : convert(value, mapping));
            } catch (IllegalArgumentException e) {
                violations.add(new Violation(mapping.property(), "column " + column + " " + e.getMessage()));
            }
        });
        return new Mapped(properties, violations);
    }

    /** Columns of the record that are not used at all. */
    static Set<String> ignored(ObjectNode fields, DataSource source, TypeDefinition type, List<String> idFields) {
        Set<String> ignored = new LinkedHashSet<>(fields.propertyNames());
        ignored.removeIf(name -> type.property(name).isPresent() || uses(source.columnMapping().keySet(), name) || idFields.contains(name)
                || uses(source.linkMappings().stream().map(LinkMapping::field).toList(), name));
        return ignored;
    }

    private static boolean uses(Iterable<String> paths, String name) {
        for (String path : paths) if (path.equals(name) || path.startsWith(name + ".")) return true;
        return false;
    }

    JsonNode convert(JsonNode value, ColumnMapping mapping) {
        if (mapping.type() == null || value.isNull()) return value;
        String text = value.isValueNode() ? value.asString("").trim() : value.toString();
        if (text.isEmpty()) return JSON.nullNode();
        try {
            return switch (mapping.type()) {
                case TEXT -> JSON.stringNode(text);
                case NUMBER -> value.isNumber() ? value : JSON.numberNode(number(text, mapping.format()));
                case BOOLEAN -> value.isBoolean() ? value : JSON.booleanNode(bool(text));
                case DATE -> JSON.stringNode(date(text, mapping.format()));
                case DATETIME -> JSON.stringNode(dateTime(value, text, mapping.format()));
                case JSON -> value.isString() ? mapper.readTree(text) : value;
            };
        } catch (DateTimeException | NumberFormatException | JacksonException e) {
            throw new IllegalArgumentException("cannot be read as " + mapping.type()
                    + (mapping.format() == null ? "" : " with the format " + mapping.format()));
        }
    }

    /** Checks a mapping when it is saved, so that a wrong pattern does not reject every record later. */
    static void check(ColumnMapping mapping) {
        if (mapping.format() == null || mapping.type() == null) return;
        try {
            switch (mapping.type()) {
                case NUMBER -> {
                    if (!Set.of(".", ",").contains(mapping.format())) throw new IllegalArgumentException();
                }
                case DATE, DATETIME -> formatter(mapping.format());
                default -> { }
            }
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("The format " + mapping.format() + " does not fit " + mapping.type());
        }
    }

    /** Accepts grouping characters: 1'234.50, 1,234.50 and, with "," as separator, 1.234,50. */
    static BigDecimal number(String text, String separator) {
        boolean comma = ",".equals(separator);
        String plain = text.replaceAll("['’\\s\\u00a0\\u202f" + (comma ? "." : ",") + "]", "");
        return new BigDecimal(comma ? plain.replace(',', '.') : plain);
    }

    private static boolean bool(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "true", "t", "yes", "y", "1", "ja", "j", "x" -> true;
            case "false", "f", "no", "n", "0", "nein", "-" -> false;
            default -> throw new NumberFormatException(text);
        };
    }

    private static String date(String text, String format) {
        if (format == null) return LocalDate.parse(text.length() > 10 ? text.substring(0, 10) : text).toString();
        return LocalDate.from(formatter(format).parse(text)).toString();
    }

    /** Without an offset the time is read as UTC. Plain numbers are seconds or milliseconds since 1970. */
    private static String dateTime(JsonNode value, String text, String format) {
        if (value.isIntegralNumber()) {
            long number = value.asLong();
            return java.time.Instant.ofEpochMilli(Math.abs(number) < 100_000_000_000L ? number * 1000 : number).toString();
        }
        if (format == null) {
            return text.length() == 10 ? LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toString() : parseIso(text);
        }
        TemporalAccessor parsed = formatter(format).parse(text);
        if (parsed.isSupported(ChronoField.OFFSET_SECONDS)) return OffsetDateTime.from(parsed).toInstant().toString();
        LocalDateTime local = parsed.isSupported(ChronoField.HOUR_OF_DAY) ? LocalDateTime.from(parsed) : LocalDate.from(parsed).atStartOfDay();
        return local.toInstant(ZoneOffset.UTC).toString();
    }

    private static String parseIso(String text) {
        String iso = text.replaceFirst("^(\\d{4}-\\d{2}-\\d{2}) ", "$1T").replaceFirst("([+-]\\d{2})$", "$1:00");
        try {
            return OffsetDateTime.parse(iso).toInstant().toString();
        } catch (DateTimeException e) {
            return LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC).toString();
        }
    }

    /** Strict, so that 31.02. is an error instead of the 28th. */
    private static DateTimeFormatter formatter(String pattern) {
        return DateTimeFormatter.ofPattern(pattern.replace("yyyy", "uuuu"), Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
    }
}
