package com.nexoai.ontology.core.pseudonym;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Placeholders for the values that name people in one conversation, such as {@code [familyName-1]}. The same value always has the
 * same placeholder, so a model can work with it without knowing it. {@link Pseudonymiser} makes and fills them.
 */
public final class Pseudonyms {

    /** What has to be kept to understand the messages of a conversation later. */
    public record State(Map<String, String> values, Map<String, String> texts, Map<String, String> fields) {}

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\[?(?<![\\w-])([A-Za-z]\\w*-\\d+)(?![\\w-])\\]?");
    private static final int SHORT = 4;

    private final Map<String, String> values;
    /** Every way in which a value is written. */
    private final Map<String, String> texts;
    /** Name of a property and a value: also numbers and single letters, which cannot be looked for in a text. */
    private final Map<String, String> fields;
    private final Map<String, List<String>> byFirstWord = new HashMap<>();
    /** The last number for each kind. */
    private final Map<String, Integer> numbers = new HashMap<>();

    Pseudonyms() {
        this(new State(new LinkedHashMap<>(), new HashMap<>(), new HashMap<>()));
    }

    Pseudonyms(State state) {
        values = new LinkedHashMap<>(state.values());
        texts = new HashMap<>(state.texts());
        fields = new HashMap<>(state.fields());
        texts.keySet().forEach(this::index);
        values.keySet().forEach(p -> numbers.merge(p.substring(0, p.lastIndexOf('-')), 1, Integer::sum));
    }

    State state() {
        return new State(values, texts, fields);
    }

    /**
     * @param kind  what the value is, such as the name of the property
     * @param value as it is stored
     * @param text  as it is written here, if that differs
     */
    void add(String kind, String value, String text) {
        String placeholder = fields.get(kind + "|" + value);
        if (placeholder == null) placeholder = texts.get(value);
        if (placeholder == null) {
            String name = kind.replaceAll("\\W", "");
            placeholder = name + "-" + numbers.merge(name, 1, Integer::sum);
            values.put(placeholder, value);
        }
        fields.put(kind + "|" + value, placeholder);
        for (String written : List.of(value, text)) {
            if (searchable(written) && texts.putIfAbsent(written, placeholder) == null) index(written);
        }
    }

    /** Whether a text is so special that it can be replaced wherever it occurs. */
    private static boolean searchable(String text) {
        long letters = text.chars().filter(Character::isLetter).count();
        return letters >= 2 || text.chars().filter(Character::isDigit).count() >= 5;
    }

    private void index(String text) {
        Matcher word = WORD.matcher(text);
        if (word.find()) byFirstWord.computeIfAbsent(word.group().toLowerCase(Locale.ROOT), w -> new ArrayList<>()).add(text);
    }

    // Hiding -------------------------------------------------------------------------------------------

    /** The text without the values that are known here. Doing it twice changes nothing. */
    public String hide(String text) {
        return replace(text, null);
    }

    /** What was replaced: {@code hiddenStart} and {@code hiddenEnd} are the place of the placeholder in the result. */
    private record Replaced(int start, int end, int hiddenStart, int hiddenEnd) {}

    private String replace(String text, List<Replaced> replaced) {
        if (text == null || byFirstWord.isEmpty()) return text;
        StringBuilder hidden = null;
        int copied = 0;
        Matcher word = WORD.matcher(text);
        for (int from = 0; word.find(from); ) {
            String longest = null;
            int start = 0;
            for (String candidate : startingWith(word.group().toLowerCase(Locale.ROOT))) {
                Matcher first = WORD.matcher(candidate);
                first.find();
                int at = word.start() - first.start();
                if (at < copied || longest != null && candidate.length() <= longest.length() || !occurs(candidate, text, at)) continue;
                longest = candidate;
                start = at;
            }
            if (longest == null) {
                from = word.end();
                continue;
            }
            if (hidden == null) hidden = new StringBuilder();
            int at = hidden.append(text, copied, start).length();
            hidden.append('[').append(texts.get(longest)).append(']');
            copied = from = start + longest.length();
            if (replaced != null) replaced.add(new Replaced(start, copied, at, hidden.length()));
        }
        return hidden == null ? text : hidden.append(text, copied, text.length()).toString();
    }

    /** A part of a text, from {@code start} until before {@code end}. */
    public record Passage(int start, int end) {}

    /**
     * Where a passage of the hidden text is in the text itself. Case and white space do not matter, and a whole word is preferred to a part of one.
     *
     * @return null if there is no such passage
     */
    public Passage locate(String text, String passage) {
        List<String> words = Stream.of(passage.strip().split("\\s+")).filter(w -> !w.isEmpty()).map(Pattern::quote).toList();
        if (words.isEmpty()) return null;
        List<Replaced> replaced = new ArrayList<>();
        String hidden = replace(text, replaced), pattern = String.join("\\s+", words);
        for (String attempt : List.of("(?<![\\p{L}\\p{N}])" + pattern + "(?![\\p{L}\\p{N}])", pattern)) {
            Matcher found = Pattern.compile(attempt, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(hidden);
            if (found.find()) return new Passage(original(replaced, found.start(), true), original(replaced, found.end(), false));
        }
        return null;
    }

    /** A position in the text for one in the hidden text. One within a placeholder is moved to the start or the end of the value. */
    private static int original(List<Replaced> replaced, int position, boolean start) {
        int shift = 0;
        for (Replaced r : replaced) {
            if (position <= r.hiddenStart()) break;
            if (position < r.hiddenEnd()) return start ? r.start() : r.end();
            shift = r.end() - r.hiddenEnd();
        }
        return position + shift;
    }

    private List<String> startingWith(String word) {
        List<String> values = byFirstWord.getOrDefault(word, List.of());
        List<String> genitive = word.endsWith("s") ? byFirstWord.getOrDefault(word.substring(0, word.length() - 1), List.of()) : List.of();
        return genitive.isEmpty() ? values : Stream.concat(values.stream(), genitive.stream()).toList();
    }

    /** Whatever the case, unless the value is so short that it could be another word. A genitive counts as well. */
    private static boolean occurs(String value, String text, int at) {
        if (!text.regionMatches(value.length() >= SHORT, at, value, 0, value.length())) return false;
        int end = at + value.length();
        if (!isWord(value.charAt(value.length() - 1)) || end == text.length() || !isWord(text.charAt(end))) return true;
        return text.charAt(end) == 's' && (end + 1 == text.length() || !isWord(text.charAt(end + 1)));
    }

    private static boolean isWord(char c) {
        return Character.isLetterOrDigit(c);
    }

    /** The same for a document. Here the names of its fields help. */
    public JsonNode hide(JsonNode document) {
        return hide(null, document);
    }

    private JsonNode hide(String field, JsonNode node) {
        switch (node) {
            case ObjectNode object -> {
                ObjectNode hidden = JsonNodeFactory.instance.objectNode();
                object.properties().forEach(e -> hidden.set(e.getKey(), hide(e.getKey(), e.getValue())));
                return hidden;
            }
            case ArrayNode array -> {
                ArrayNode hidden = JsonNodeFactory.instance.arrayNode();
                array.forEach(e -> hidden.add(hide(field, e)));
                return hidden;
            }
            default -> {
                if (node.isNull()) return node;
                String known = fields.get(field + "|" + node.asString());
                if (known != null) return JsonNodeFactory.instance.stringNode("[" + known + "]");
                return node.isString() ? JsonNodeFactory.instance.stringNode(hide(node.stringValue())) : node;
            }
        }
    }

    // Showing ------------------------------------------------------------------------------------------

    /** The text with the values again. A model does not always repeat the brackets. */
    public String show(String text) {
        return text == null || values.isEmpty() ? text : PLACEHOLDER.matcher(text).replaceAll(m ->
                Matcher.quoteReplacement(values.getOrDefault(m.group(1), m.group())));
    }

    public JsonNode show(JsonNode node) {
        return switch (node) {
            case ObjectNode object -> {
                ObjectNode shown = JsonNodeFactory.instance.objectNode();
                object.properties().forEach(e -> shown.set(e.getKey(), show(e.getValue())));
                yield shown;
            }
            case ArrayNode array -> {
                ArrayNode shown = JsonNodeFactory.instance.arrayNode();
                array.forEach(e -> shown.add(show(e)));
                yield shown;
            }
            default -> node.isString() ? JsonNodeFactory.instance.stringNode(show(node.stringValue())) : node;
        };
    }
}
