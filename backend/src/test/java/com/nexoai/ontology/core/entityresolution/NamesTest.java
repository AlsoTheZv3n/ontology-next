package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.schema.MatchRules.Normalization;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class NamesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Apple Inc.                     | APPLE INC /CA/
            Nestlé S.A.                    | NESTLE SA
            Procter & Gamble Co            | The Procter and Gamble Company
            McDonald's Corporation         | MCDONALDS CORP
            Roche Holding AG               | Roche
            Enel S.p.A.                    | ENEL SPA
            """)
    void company_names_without_the_legal_form(String a, String b) {
        assertThat(Names.normalize(a, Normalization.LEGAL_NAME)).isEqualTo(Names.normalize(b, Normalization.LEGAL_NAME)).isNotBlank();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            COOK TIMOTHY D                 | Mr. Timothy D. Cook
            Müller, Hans                   | Hans Muller
            O'Brien, Deirdre               | Deirdre O'Brien
            """)
    void names_of_persons_in_any_order(String a, String b) {
        assertThat(Names.normalize(a, Normalization.PERSON_NAME)).isEqualTo(Names.normalize(b, Normalization.PERSON_NAME)).isNotBlank();
    }

    @ParameterizedTest
    @CsvSource({"The Group,the group", "AG,ag", "X,x"})
    void a_name_never_becomes_empty(String name, String expected) {
        assertThat(Names.normalize(name, Normalization.LEGAL_NAME)).isEqualTo(expected);
    }
}
