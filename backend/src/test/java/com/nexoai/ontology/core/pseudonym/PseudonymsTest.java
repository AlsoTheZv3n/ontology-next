package com.nexoai.ontology.core.pseudonym;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PseudonymsTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final Pseudonyms names = new Pseudonyms();

    @Test
    void the_same_value_has_the_same_placeholder_in_every_form() {
        names.add("familyName", "Müller", "Müller");
        names.add("familyName", "Müller-Berg", "Müller-Berg");
        names.add("birthDate", "1951-02-03", "3.2.1951");
        String hidden = names.hide("Frau MÜLLER, geb. 3.2.1951, war mit Müllers Mann und Eva Müller-Berg da; Müllerei. 1951-02-03");
        assertThat(hidden).isEqualTo("Frau [familyName-1], geb. [birthDate-1], war mit [familyName-1]s Mann und Eva [familyName-2] da; Müllerei. [birthDate-1]");
        assertThat(names.hide(hidden)).isEqualTo(hidden);
        assertThat(names.show("familyName-1 and [familyName-2], born [birthDate-1], [familyName-9] [edgar, 2024-12-31]")).isEqualTo("Müller and Müller-Berg, born 1951-02-03, [familyName-9] [edgar, 2024-12-31]");
    }

    @Test
    void short_values_and_numbers_are_replaced_where_the_field_says_what_they_are() {
        names.add("houseNumber", "7", "7");
        names.add("familyName", "Li", "Li");
        assertThat(names.hide(JSON.readTree("{\"houseNumber\": 7, \"count\": 7, \"text\": \"7 li, Li\", \"list\": [{\"familyName\": \"Li\"}], \"none\": null}")))
                .isEqualTo(JSON.readTree("{\"houseNumber\": \"[houseNumber-1]\", \"count\": 7, \"text\": \"7 li, [familyName-1]\", \"list\": [{\"familyName\": \"[familyName-1]\"}], \"none\": null}"));
    }

    @Test
    void a_passage_is_found_in_the_text_that_was_hidden() {
        names.add("person", "Eva Muster", "Eva Muster");
        names.add("birthDate", "1951-02-03", "3.2.1951");
        String text = "Frau Eva Muster, geb. 3.2.1951,\n  zahlt 1512 CHF für 12 Tage in  Bern, sagt Eva Muster.";
        Map<String, String> passages = new LinkedHashMap<>(Map.of("[person-1]", "Eva Muster", "person-1", "Eva Muster", "Frau [person-1], geb. [birthDate-1]", "Frau Eva Muster, geb. 3.2.1951",
                "[birthDate-1], zahlt 1512 chf", "3.2.1951,\n  zahlt 1512 CHF", "12", "12", "51", "51", "in Bern, sagt [person-1].", "in  Bern, sagt Eva Muster."));
        passages.forEach((hidden, expected) -> {
            Pseudonyms.Passage at = names.locate(text, hidden);
            assertThat(text.substring(at.start(), at.end())).as(hidden).isEqualTo(expected);
        });
        assertThat(names.locate(text, "12").start()).as("not the one within 1512").isEqualTo(text.indexOf("12 Tage"));
        for (String wrong : new String[]{"Basel", "", " ", "[person-2]", "1951-02-03"}) assertThat(names.locate(text, wrong)).as(wrong).isNull();
    }

    @Test
    void the_state_can_be_kept() {
        names.add("familyName", "Muster", "Muster");
        Pseudonyms later = new Pseudonyms(JSON.readValue(JSON.writeValueAsString(names.state()), Pseudonyms.State.class));
        later.add("familyName", "Beispiel", "Beispiel");
        assertThat(later.hide("Muster Beispiel")).isEqualTo("[familyName-1] [familyName-2]");
    }

    @Test
    void candidates_are_words_and_names_of_several_words() {
        Map<String, String> found = new LinkedHashMap<>();
        Pseudonymiser.candidates("What about muster, born 3.2.1951, of Kuhgasse 1 (MRN-1)? See Zwingliwegs report", found);
        assertThat(found).containsEntry("Muster", "muster").containsEntry("1951-02-03", "3.2.1951").containsKeys("Kuhgasse 1", "MRN-1", "Zwingliweg").doesNotContainKeys("of", "about muster");
    }
}
