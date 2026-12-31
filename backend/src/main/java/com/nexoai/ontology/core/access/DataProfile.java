package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Which data a person or an API key can see and change, see docs/adr/0007-data-profiles.md. */
public record DataProfile(UUID id, String name, String description, Rules rules) {

    public enum Visibility {
        VISIBLE,
        /** The same value always looks the same, but does not say whom it is about. For identifying values only. */
        PSEUDONYM,
        HIDDEN
    }

    public enum Level {
        NONE, READ, WRITE;

        boolean includes(Level other) {
            return ordinal() >= other.ordinal();
        }
    }

    /**
     * @param otherTypes what can be done with types that {@code types} does not name
     * @param purpose    is in every entry of the access log
     * @param export     whether data can be exported, as far as it is visible
     * @param emergency  whether the restrictions can be lifted for some time by stating a reason
     */
    public record Rules(Visibility identifying, Visibility clinical, Level otherTypes, Map<String, TypeRule> types, String purpose, boolean export, boolean emergency) {
        public Rules {
            identifying = identifying == null ? Visibility.VISIBLE : identifying;
            clinical = clinical == null ? Visibility.VISIBLE : clinical;
            otherTypes = otherTypes == null ? Level.WRITE : otherTypes;
            types = types == null ? Map.of() : Map.copyOf(types);
            purpose = purpose == null || purpose.isBlank() ? null : purpose.trim();
            if (clinical == Visibility.PSEUDONYM) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Clinical values are visible or hidden; there is no pseudonym for them");
            if (purpose != null && purpose.length() > 200) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The purpose can have up to 200 characters");
        }
    }

    /** Exceptions for one type; null stands for what the profile says in general. */
    public record TypeRule(Level level, Visibility identifying, Visibility clinical, RowRule rows) {
        public TypeRule {
            if (clinical == Visibility.PSEUDONYM) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Clinical values are visible or hidden; there is no pseudonym for them");
        }
    }

    /**
     * Which objects of the type are visible. Either those that lead over {@code path} to one of {@code objects}, or those whose
     * {@code property} has one of {@code values}.
     *
     * @param path names of link types, starting at the type of the rule
     */
    public record RowRule(List<String> path, List<UUID> objects, String property, List<JsonNode> values) {
        public RowRule {
            path = path == null ? List.of() : List.copyOf(path);
            objects = objects == null ? List.of() : List.copyOf(objects);
            values = values == null ? List.of() : List.copyOf(values);
            boolean linked = !path.isEmpty() && !objects.isEmpty(), valued = property != null && !values.isEmpty();
            if (linked == valued || path.isEmpty() != objects.isEmpty() || (property == null) != values.isEmpty()) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A restriction of rows needs either path and objects, or property and values");
            }
            if (path.size() > 4 || objects.size() > 200 || values.size() > 200) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A restriction of rows can have up to 4 links, and up to 200 objects or values");
            }
        }
    }
}
