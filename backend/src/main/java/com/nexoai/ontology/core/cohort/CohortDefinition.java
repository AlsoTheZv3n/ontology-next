package com.nexoai.ontology.core.cohort;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ObjectQuery.Operator;

import java.math.BigDecimal;
import java.util.List;

/** A group of patients: those who meet all criteria. See docs/cohorts.md. */
public record CohortDefinition(List<Criterion> criteria) {

    private static final int MAX_CRITERIA = 20, MAX_CODES = 100;

    public enum Kind { CONDITION, MEDICATION, VALUE, AGE, SEX }

    /**
     * Which of the fields count depends on the kind.
     *
     * @param codes        CONDITION, MEDICATION: one of them has to match
     * @param system       address of the code system; null for any
     * @param subcodes     whether more specific codes match as well, which is the default
     * @param active       CONDITION: the illness is not over; MEDICATION: the prescription is in use
     * @param metric       VALUE: the last value is compared
     * @param unit         VALUE: only values in this unit count. Has to be given if there are several
     * @param from         AGE: in completed years at the end of the year; the same for {@code to}, which is included
     * @param values       SEX
     * @param withinMonths CONDITION, MEDICATION, VALUE: only what happened in so many months before the day of reference
     * @param absent       turns the criterion around: no such condition, medication or value
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Criterion(Kind kind, List<String> codes, String system, Boolean subcodes, Boolean active, String metric, Operator operator, BigDecimal value, String unit,
                            Integer from, Integer to, List<String> values, Integer withinMonths, Boolean absent) {

        public Criterion {
            if (kind == null) throw invalid("Every criterion needs a kind: CONDITION, MEDICATION, VALUE, AGE or SEX");
            codes = codes == null || codes.isEmpty() ? null : codes.stream().map(String::trim).distinct().toList();
            values = values == null || values.isEmpty() ? null : List.copyOf(values);
            if (withinMonths != null && (withinMonths < 1 || withinMonths > 1200)) throw invalid("withinMonths has to be between 1 and 1200");
            switch (kind) {
                case CONDITION, MEDICATION -> {
                    if (codes == null || codes.size() > MAX_CODES) throw invalid(kind + " needs 1 to " + MAX_CODES + " codes");
                    if (!codes.stream().allMatch(c -> c.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}./-]{0,49}"))) throw invalid("A code has letters, digits, dots and dashes: " + codes);
                }
                case VALUE -> {
                    if (metric == null || metric.isBlank()) throw invalid("VALUE needs a metric");
                    if (!negated(absent) && (value == null) != (operator == null)) throw invalid("VALUE needs an operator and a value, or none of them for any value");
                    if (negated(absent) && operator != null) throw invalid("VALUE with absent means that there is no value at all, so it takes no operator");
                    if (operator != null && !List.of(Operator.GREATER_THAN, Operator.GREATER_OR_EQUAL, Operator.LESS_THAN, Operator.LESS_OR_EQUAL, Operator.EQUALS).contains(operator)) {
                        throw invalid("Values are compared with GREATER_THAN, GREATER_OR_EQUAL, LESS_THAN, LESS_OR_EQUAL or EQUALS");
                    }
                }
                case AGE -> {
                    if (from == null && to == null || from != null && from < 0 || to != null && to > 150 || from != null && to != null && from > to) throw invalid("AGE needs from, to, or both, in years");
                }
                case SEX -> {
                    if (values == null) throw invalid("SEX needs values, such as female");
                }
            }
        }

        private static boolean negated(Boolean absent) {
            return Boolean.TRUE.equals(absent);
        }

        /** Whether the patients without it are meant. */
        public boolean without() {
            return negated(absent);
        }

        public boolean withSubcodes() {
            return !Boolean.FALSE.equals(subcodes);
        }

        /** For people: what this criterion asks for. */
        public String describe() {
            String period = withinMonths == null ? "" : " in the last " + (withinMonths == 1 ? "month" : withinMonths + " months");
            return switch (kind) {
                case CONDITION, MEDICATION -> (without() ? "no " : "") + (Boolean.TRUE.equals(active) ? "active " : "") + kind.name().toLowerCase() + " " + String.join(" or ", codes)
                        + (system == null ? "" : " of " + system) + (withSubcodes() ? ", including more specific codes" : "") + period;
                case VALUE -> without() ? "no value of " + metric + period : operator == null ? "any value of " + metric + period : "last value of " + metric + period + " " + switch (operator) {
                    case GREATER_THAN -> ">";
                    case GREATER_OR_EQUAL -> ">=";
                    case LESS_THAN -> "<";
                    case LESS_OR_EQUAL -> "<=";
                    default -> "=";
                } + " " + value.toPlainString() + (unit == null ? "" : " " + unit);
                case AGE -> from == null ? "age up to " + to : to == null ? "age " + from + " and older" : "age " + from + " to " + to;
                case SEX -> "sex " + String.join(" or ", values);
            };
        }
    }

    public CohortDefinition {
        if (criteria == null || criteria.isEmpty() || criteria.size() > MAX_CRITERIA) throw invalid("A cohort has 1 to " + MAX_CRITERIA + " criteria");
        criteria = List.copyOf(criteria);
    }

    public List<String> describe() {
        return criteria.stream().map(Criterion::describe).toList();
    }

    static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
