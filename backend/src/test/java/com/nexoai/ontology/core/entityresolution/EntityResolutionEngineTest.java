package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.entityresolution.EntityResolutionEngine.Candidate;
import com.nexoai.ontology.core.entityresolution.EntityResolutionEngine.MatchType;
import com.nexoai.ontology.core.domain.UnknownProperties;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EntityResolutionEngineTest {

    private static final UUID TYPE = UUID.randomUUID();
    private final ObjectStore store = mock(ObjectStore.class);
    private final SchemaCatalog schema = mock(SchemaCatalog.class);
    private final EntityResolutionEngine engine = new EntityResolutionEngine(store, schema);

    private static OntologyObject object(String json) {
        return OntologyObject.builder().id(UUID.randomUUID()).objectTypeId(TYPE)
                .properties(new ObjectMapper().readTree(json)).build();
    }

    @Test
    void an_equal_identity_field_is_an_exact_match_whatever_the_name() {
        Candidate c = EntityResolutionEngine.compare(object("{\"name\":\"Acme\",\"email\":\"Info@Acme.com \"}"),
                object("{\"name\":\"Something else\",\"email\":\"info@acme.com\"}")).orElseThrow();
        assertThat(c.matchType()).isEqualTo(MatchType.EXACT);
        assertThat(c.confidence()).isEqualTo(0.99);
        assertThat(c.features()).containsEntry("field", "email");
    }

    @Test
    void phone_numbers_are_compared_without_formatting() {
        assertThat(EntityResolutionEngine.compare(object("{\"phone\":\"+41 79 123 45 67\"}"),
                object("{\"phone\":\"0041791234567\"}"))).isPresent();
    }

    @Test
    void a_similar_name_is_a_fuzzy_match_below_certainty() {
        Candidate c = EntityResolutionEngine.compare(object("{\"name\":\"Acme Corporation\"}"),
                object("{\"name\":\"Acme Corp\"}")).orElseThrow();
        assertThat(c.matchType()).isEqualTo(MatchType.FUZZY);
        assertThat(c.confidence()).isBetween(0.75, 0.95);
    }

    @Test
    void different_names_and_missing_values_do_not_match() {
        assertThat(EntityResolutionEngine.compare(object("{\"name\":\"Acme Corp\"}"), object("{\"name\":\"Globex Industries\"}"))).isEmpty();
        assertThat(EntityResolutionEngine.compare(object("{\"email\":\"\"}"), object("{\"email\":\"\"}"))).isEmpty();
        assertThat(EntityResolutionEngine.compare(object("{}"), object("{}"))).isEmpty();
    }

    @Test
    void candidates_are_ordered_by_confidence_and_limited() {
        OntologyObject fuzzy = object("{\"name\":\"Acme Corp\",\"email\":\"other@x.com\"}");
        OntologyObject exact = object("{\"name\":\"Different\",\"email\":\"info@acme.com\"}");
        when(schema.type(TYPE)).thenReturn(new TypeDefinition(TYPE, "Company", "Company", null, UnknownProperties.REJECT, 1, List.of(), null, null));
        when(store.candidates(any(), any(), any(), anyInt())).thenReturn(List.of(fuzzy, exact));
        OntologyObject subject = object("{\"name\":\"Acme Corporation\",\"email\":\"info@acme.com\"}");

        assertThat(engine.findDuplicates(subject, 10)).extracting(Candidate::objectId)
                .containsExactly(exact.getId(), fuzzy.getId());
        assertThat(engine.findDuplicates(subject, 1)).hasSize(1);
    }

    @Test
    void objects_that_match_share_a_blocking_key() {
        var mapper = new ObjectMapper();
        assertThat(BlockingKeys.of(mapper.readTree("{\"name\":\"Acme Corporation\"}"), null))
                .containsAnyElementsOf(BlockingKeys.of(mapper.readTree("{\"name\":\"Akme Corp\"}"), null));
        assertThat(BlockingKeys.of(mapper.readTree("{\"name\":\"Žluťoučký kůň\",\"phone\":\"+41 79 1\"}"), null)).hasSize(2);
        assertThat(BlockingKeys.of(mapper.readTree("{\"name\":\"東京\"}"), null)).containsExactly("name:東京");
    }

    @Test
    void jaro_winkler_reference_values() {
        assertThat(EntityResolutionEngine.jaroWinkler("martha", "marhta")).isCloseTo(0.961, within(0.001));
        assertThat(EntityResolutionEngine.jaroWinkler("dixon", "dicksonx")).isCloseTo(0.813, within(0.001));
        assertThat(EntityResolutionEngine.jaroWinkler("abc", "xyz")).isZero();
        assertThat(EntityResolutionEngine.jaroWinkler("", "")).isEqualTo(1.0);
    }

    @Test
    void long_texts_are_equal_or_not() {
        String text = "x".repeat(100_000);
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertThat(EntityResolutionEngine.jaroWinkler(text + "1", text + "2")).isZero());
        assertThat(EntityResolutionEngine.jaroWinkler(text, "x".repeat(100_000))).isEqualTo(1.0);
        String name = "n".repeat(EntityResolutionEngine.MAX_LENGTH - 1);
        assertThat(EntityResolutionEngine.jaroWinkler(name + "1", name + "2")).isGreaterThan(0.99);
    }
}
