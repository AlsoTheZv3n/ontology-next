package com.nexoai.ontology.core.action;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** Checks the parameters of an action against the rules of its type. */
final class RuleChecker {

    private RuleChecker() {}

    static List<String> check(List<ActionType.Rule> rules, JsonNode params) {
        List<String> errors = new ArrayList<>();
        for (ActionType.Rule rule : rules) {
            JsonNode value = params.get(rule.property());
            boolean missing = value == null || value.isNull();
            String[] parts = rule.rule().split(":", 2);
            boolean ok = switch (parts[0]) {
                case "NOT_NULL" -> !missing;
                case "MIN" -> missing || value.asDouble(Double.NaN) >= Double.parseDouble(parts[1]);
                case "MAX" -> missing || value.asDouble(Double.NaN) <= Double.parseDouble(parts[1]);
                case "REGEX" -> missing || Pattern.matches(parts[1], value.asString(""));
                default -> false;
            };
            if (!ok) errors.add(rule.errorMessage());
        }
        return errors;
    }

    /** Explains what is wrong with a rule, or returns null. */
    static String problem(ActionType.Rule rule) {
        String[] parts = rule.rule().split(":", 2);
        try {
            switch (parts[0]) {
                case "NOT_NULL" -> { return null; }
                case "MIN", "MAX" -> Double.parseDouble(parts[1]);
                case "REGEX" -> Pattern.compile(parts[1]);
                default -> { return "Unknown rule " + rule.rule(); }
            }
            return null;
        } catch (NumberFormatException | PatternSyntaxException | ArrayIndexOutOfBoundsException e) {
            return "Invalid rule " + rule.rule();
        }
    }
}
