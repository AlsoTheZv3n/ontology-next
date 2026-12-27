package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.object.ObjectStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Finds objects that probably describe the same thing: an equal identity field (e-mail, phone, tax
 * number …) or a similar name. Only objects that share a {@link BlockingKeys blocking key} are compared.
 */
@Service
@RequiredArgsConstructor
public class EntityResolutionEngine {

    static final double EXACT_CONFIDENCE = 0.99;
    static final double MAX_FUZZY_CONFIDENCE = 0.95;
    static final double MIN_CONFIDENCE = 0.75;
    private static final int MAX_CANDIDATES = 200;

    public enum MatchType { EXACT, FUZZY }

    public record Candidate(UUID objectId, MatchType matchType, double confidence, Map<String, Object> features) {}

    private final ObjectStore objects;

    /** The best candidates, highest confidence first. */
    public List<Candidate> findDuplicates(OntologyObject subject, int limit) {
        var keys = BlockingKeys.of(subject.getProperties());
        return objects.candidates(subject.getObjectTypeId(), subject.getId(), keys, MAX_CANDIDATES).stream()
                .map(peer -> compare(subject, peer).orElse(null))
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingDouble(Candidate::confidence).reversed())
                .limit(limit).toList();
    }

    static Optional<Candidate> compare(OntologyObject subject, OntologyObject peer) {
        JsonNode a = subject.getProperties(), b = peer.getProperties();
        for (String field : BlockingKeys.IDENTITY_FIELDS) {
            String left = BlockingKeys.normalize(field, BlockingKeys.text(a, field));
            if (!left.isEmpty() && left.equals(BlockingKeys.normalize(field, BlockingKeys.text(b, field)))) {
                return Optional.of(new Candidate(peer.getId(), MatchType.EXACT, EXACT_CONFIDENCE, Map.of("field", field)));
            }
        }
        for (String field : BlockingKeys.NAME_FIELDS) {
            String left = BlockingKeys.text(a, field), right = BlockingKeys.text(b, field);
            if (left.isBlank() || right.isBlank()) continue;
            double similarity = jaroWinkler(left.toLowerCase(Locale.ROOT), right.toLowerCase(Locale.ROOT));
            if (similarity >= MIN_CONFIDENCE) {
                return Optional.of(new Candidate(peer.getId(), MatchType.FUZZY, Math.min(similarity, MAX_FUZZY_CONFIDENCE),
                        Map.of("field", field, "similarity", Math.round(similarity * 1000) / 1000.0)));
            }
        }
        return Optional.empty();
    }

    /** Similarity between 0 and 1 that favours a common beginning, as in "Acme Corp" and "Acme Corporation". */
    static double jaroWinkler(String a, String b) {
        if (a.equals(b)) return 1.0;
        if (a.isEmpty() || b.isEmpty()) return 0.0;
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
