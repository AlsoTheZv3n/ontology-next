package com.nexoai.ontology.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * The states that objects of a type go through. Whoever changes an object here can only take one of the transitions. Data sources are
 * not held to it: they report what has happened elsewhere.
 *
 * @param property an ENUM property that holds the state
 * @param initial  the state of a new object
 */
public record Lifecycle(String property, String initial, List<Transition> transitions) {

    /** @param action if given, only this action can make the transition, with its rules, approval and side effects */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Transition(String from, String to, String action) {}

    public Lifecycle {
        transitions = transitions == null ? List.of() : List.copyOf(transitions);
    }

    /** The ways out of a state. An object without a state, from the time before there was a lifecycle, begins at the start. */
    public List<Transition> from(String state) {
        return state == null ? List.of(new Transition(null, initial, null)) : transitions.stream().filter(t -> t.from().equals(state)).toList();
    }
}
