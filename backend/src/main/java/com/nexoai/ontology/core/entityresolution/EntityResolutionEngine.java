package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.MatchRules.Similarity;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Finds objects that probably describe the same thing, by the {@link MatchRules} of their type: an equal
 * identifier, or else a similar name. Types without rules use common fields such as e-mail and name, and
 * nothing is merged without a person. Only objects that share a {@link BlockingKeys blocking key}, or lead to
 * the same object if the rules say so, are compared.
 */
@Service
@RequiredArgsConstructor
public class EntityResolutionEngine {

    static final double EXACT_CONFIDENCE = 0.99;
    static final double MAX_FUZZY_CONFIDENCE = 0.95;
    static final double MIN_CONFIDENCE = 0.75;
    /** An equal identifier, although a more reliable one differs. */
    static final double CONTRADICTION = 0.8;
    private static final int MAX_CANDIDATES = 200;
    /** Longer texts are no names. The comparison takes time that grows with the square of the length. */
    static final int MAX_LENGTH = 200;

    public enum MatchType { EXACT, FUZZY }

    /** @param merge the rules say that the pair needs no review */
    public record Candidate(UUID objectId, MatchType matchType, double confidence, boolean merge, Map<String, Object> features) {}

    private final ObjectStore objects;
    private final SchemaCatalog schema;

    /** The best candidates, highest confidence first. */
    public List<Candidate> findDuplicates(OntologyObject subject, int limit) {
        MatchRules rules = schema.type(subject.getObjectTypeId()).matchRules();
        Map<UUID, OntologyObject> peers = new LinkedHashMap<>();
        objects.candidates(subject.getObjectTypeId(), subject.getId(), BlockingKeys.of(subject.getProperties(), rules), MAX_CANDIDATES)
                .forEach(o -> peers.put(o.getId(), o));
        Similarity similarity = rules == null ? null : rules.similarity();
        List<OntologyObject> related = similarity == null || similarity.within() == null ? List.of()
                : objects.sharingLink(subject, schema.link(similarity.within()), MAX_CANDIDATES);
        related.forEach(o -> peers.put(o.getId(), o));
        return peers.values().stream()
                .map(peer -> (rules == null ? compare(subject, peer) : compare(subject, peer, rules, related.contains(peer))).orElse(null))
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(Candidate::merge).thenComparingDouble(Candidate::confidence).reversed())
                .limit(limit).toList();
    }

    /** @param related both lead to the same object, see {@link Similarity#within} */
    static Optional<Candidate> compare(OntologyObject subject, OntologyObject peer, MatchRules rules, boolean related) {
        JsonNode a = subject.getProperties(), b = peer.getProperties();
        String different = null;
        for (MatchRules.Key key : rules.keys()) {
            String left = BlockingKeys.value(a, key), right = BlockingKeys.value(b, key), name = String.join(" + ", key.properties());
            if (left == null || right == null) continue;
            if (!left.equals(right)) {
                if (different == null) different = name;
                continue;
            }
            return Optional.of(different == null
                    ? new Candidate(peer.getId(), MatchType.EXACT, EXACT_CONFIDENCE, key.merge(), Map.of("field", name))
                    : new Candidate(peer.getId(), MatchType.EXACT, CONTRADICTION, false, Map.of("field", name, "differentField", different)));
        }
        Similarity s = rules.similarity();
        if (different != null || s == null || s.within() != null && !related) return Optional.empty();
        String left = Names.normalize(BlockingKeys.text(a, s.property()), s.normalization()), right = Names.normalize(BlockingKeys.text(b, s.property()), s.normalization());
        if (left.isEmpty() || right.isEmpty()) return Optional.empty();
        double similarity = jaroWinkler(left, right);
        if (similarity < s.review()) return Optional.empty();
        return Optional.of(new Candidate(peer.getId(), MatchType.FUZZY, Math.min(similarity, MAX_FUZZY_CONFIDENCE), s.merge() != null && similarity >= s.merge(),
                Map.of("field", s.property(), "similarity", rounded(similarity))));
    }

    static Optional<Candidate> compare(OntologyObject subject, OntologyObject peer) {
        JsonNode a = subject.getProperties(), b = peer.getProperties();
        for (String field : BlockingKeys.IDENTITY_FIELDS) {
            String left = BlockingKeys.normalize(field, BlockingKeys.text(a, field));
            if (!left.isEmpty() && left.equals(BlockingKeys.normalize(field, BlockingKeys.text(b, field)))) {
                return Optional.of(new Candidate(peer.getId(), MatchType.EXACT, EXACT_CONFIDENCE, false, Map.of("field", field)));
            }
        }
        for (String field : BlockingKeys.NAME_FIELDS) {
            String left = BlockingKeys.text(a, field), right = BlockingKeys.text(b, field);
            if (left.isBlank() || right.isBlank()) continue;
            double similarity = jaroWinkler(left.toLowerCase(Locale.ROOT), right.toLowerCase(Locale.ROOT));
            if (similarity >= MIN_CONFIDENCE) {
                return Optional.of(new Candidate(peer.getId(), MatchType.FUZZY, Math.min(similarity, MAX_FUZZY_CONFIDENCE), false,
                        Map.of("field", field, "similarity", rounded(similarity))));
            }
        }
        return Optional.empty();
    }

    private static double rounded(double similarity) {
        return Math.round(similarity * 1000) / 1000.0;
    }

    /** Similarity between 0 and 1 that favours a common beginning, as in "Acme Corp" and "Acme Corporation". Long texts are equal or not. */
    static double jaroWinkler(String a, String b) {
        if (a.equals(b)) return 1.0;
        if (a.isEmpty() || b.isEmpty() || Math.max(a.length(), b.length()) > MAX_LENGTH) return 0.0;
        int window = Math.max(0, Math.max(a.length(), b.length()) / 2 - 1);
        boolean[] matchedA = new boolean[a.length()], matchedB = new boolean[b.length()];
        int matches = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = Math.max(0, i - window); j < Math.min(i + window + 1, b.length()); j++) {
                if (matchedB[j] || a.charAt(i) != b.charAt(j)) continue;
                matchedA[i] = matchedB[j] = true;
                matches++;
                break;
            }
        }
        if (matches == 0) return 0.0;
        int outOfOrder = 0;
        for (int i = 0, k = 0; i < a.length(); i++) {
            if (!matchedA[i]) continue;
            while (!matchedB[k]) k++;
            if (a.charAt(i) != b.charAt(k++)) outOfOrder++;
        }
        double m = matches;
        double jaro = (m / a.length() + m / b.length() + (m - outOfOrder / 2.0) / m) / 3.0;
        int prefix = 0;
        while (prefix < Math.min(4, Math.min(a.length(), b.length())) && a.charAt(prefix) == b.charAt(prefix)) prefix++;
        return jaro + prefix * 0.1 * (1 - jaro);
    }
}
