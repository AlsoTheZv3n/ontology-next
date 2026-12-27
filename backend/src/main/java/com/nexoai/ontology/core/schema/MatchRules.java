package com.nexoai.ontology.core.schema;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * How objects of a type are recognised as the same, and which source is believed.
 *
 * @param keys       identifiers, the most reliable first. Two objects with an equal key are the same, unless a more
 *                   reliable key says that they are not; such a pair is left to a person.
 * @param similarity for objects without a common key; may be null
 * @param priority   by property, names of data sources in the order in which they are believed. Sources that are not
 *                   listed follow, by their own priority.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record MatchRules(List<Key> keys, Similarity similarity, Map<String, List<String>> priority) {

    /**
     * @param properties all of them have to be equal, for example ticker and exchange
     * @param merge      merge without asking
     */
    public record Key(List<String> properties, boolean merge) {}

    /**
     * @param property      a name
     * @param normalization what is ignored in the comparison
     * @param review        similarity between 0 and 1 from which a pair is proposed
     * @param merge         similarity from which a pair is merged without asking; null for never
     * @param within        a link type: only objects that lead to the same object are compared
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Similarity(String property, Normalization normalization, double review, Double merge, String within) {
        public Similarity {
            normalization = normalization == null ? Normalization.NONE : normalization;
        }
    }

    public enum Normalization {
        /** Upper and lower case, accents and punctuation. */
        NONE,
        /** Also the legal form: AG, Inc., GmbH … */
        LEGAL_NAME,
        /** Also the order of the names, and initials. */
        PERSON_NAME
    }

    public MatchRules {
        keys = keys == null ? List.of() : keys;
        priority = priority == null ? Map.of() : priority;
    }
}
