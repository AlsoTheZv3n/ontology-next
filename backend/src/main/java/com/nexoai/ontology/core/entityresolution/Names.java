package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.schema.MatchRules.Normalization;
import org.apache.commons.codec.language.Soundex;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Brings names into a form in which they can be compared. */
final class Names {

    private static final Soundex SOUNDEX = new Soundex();
    /** After removal of punctuation, so {@code S.p.A.} is {@code spa}. */
    private static final Set<String> LEGAL_FORMS = Set.of("ag", "sa", "se", "inc", "incorporated", "corp", "corporation", "co", "company", "companies",
            "ltd", "limited", "llc", "llp", "lp", "plc", "gmbh", "sarl", "sagl", "spa", "srl", "nv", "bv", "ab", "asa", "as", "oyj", "kg", "kgaa", "ohg",
            "holding", "holdings", "group", "the", "de", "new");

    private Names() {}

    static String normalize(String name, Normalization how) {
        String plain = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replaceAll("(?<=\\b\\p{L})\\.(?=\\p{L}\\b)", "")            // s.a. -> sa
                .replaceAll("/[a-z]{2,3}/?", " ")                              // "/DE/" as the SEC writes the state
                .replace("'", "").replace("&", " and ").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
        return switch (how) {
            case NONE -> plain;
            case LEGAL_NAME -> {
                String core = Arrays.stream(plain.split(" ")).filter(w -> !LEGAL_FORMS.contains(w)).collect(Collectors.joining(" "));
                yield core.isEmpty() ? plain : core.replaceAll("^and | and$", "");
            }
            case PERSON_NAME -> {
                String core = Arrays.stream(plain.split(" ")).filter(w -> w.length() > 1 && !Set.of("dr", "mr", "mrs", "ms", "jr", "sr", "ii", "iii", "prof").contains(w))
                        .sorted().collect(Collectors.joining(" "));
                yield core.isEmpty() ? plain : core;
            }
        };
    }

    /** Names that sound alike get the same key. Uses the first word of a normalized name. */
    static String sound(String normalized) {
        String word = normalized.split(" ")[0];
        if (word.matches("[a-z]+")) return SOUNDEX.encode(word);
        return word.substring(0, Math.min(3, word.length()));
    }
}
