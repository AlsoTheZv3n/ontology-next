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
