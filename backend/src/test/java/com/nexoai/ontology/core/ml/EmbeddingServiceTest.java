package com.nexoai.ontology.core.ml;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class EmbeddingServiceTest {

    private static EmbeddingService service;

    @BeforeAll
    static void setUp() {
        service = new EmbeddingService(new SimpleMeterRegistry(), "", false, false);
        service.init();
    }

    @Test
    void embed_empty_string_returns_zero_vector() {
        float[] v = service.embed("");
        assertThat(v).hasSize(EmbeddingService.EMBEDDING_DIMENSION);
        for (float f : v) assertThat(f).isZero();
    }

    @Test
    void embed_null_returns_zero_vector() {
        float[] v = service.embed(null);
        assertThat(v).hasSize(EmbeddingService.EMBEDDING_DIMENSION);
    }

    @Test
    void embed_returns_correct_dimension() {
        float[] v = service.embed("hello world");
        assertThat(v).hasSize(EmbeddingService.EMBEDDING_DIMENSION);
    }

    @Test
    void embed_produces_normalized_vector() {
        float[] v = service.embed("the quick brown fox");
        double norm = 0;
        for (float f : v) norm += f * f;
        norm = Math.sqrt(norm);
        // Both real model and fallback produce normalized vectors
        assertThat(norm).isCloseTo(1.0, within(0.01));
    }

    @Test
    void embed_is_deterministic() {
        float[] v1 = service.embed("some text");
        float[] v2 = service.embed("some text");
        assertThat(v1).containsExactly(v2);
    }

    @Test
    void different_texts_produce_different_embeddings() {
        float[] a = service.embed("customers with high revenue");
        float[] b = service.embed("pizza with pepperoni");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void fallback_vectors_are_reported_under_their_own_model_name() {
        assertThat(service.isRealModelAvailable()).isFalse();
        assertThat(service.getModelName()).isEqualTo("hash-fallback");
    }

    @Test
    void missing_model_stops_startup_when_fail_fast_is_on() {
        EmbeddingService strict = new EmbeddingService(new SimpleMeterRegistry(), "", true, false);
        assertThatThrownBy(strict::init)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nexo.ml.model-path");
    }

    /** Runs against the real model: -Dnexo.ml.test.model-path=/path/to/all-MiniLM-L6-v2 */
    @Test
    @EnabledIfSystemProperty(named = "nexo.ml.test.model-path", matches = ".+")
    void real_model_separates_related_from_unrelated_texts() {
        EmbeddingService real = new EmbeddingService(new SimpleMeterRegistry(),
                System.getProperty("nexo.ml.test.model-path"), true, false);
        real.init();
        try {
            float[] query = real.embed("high revenue enterprise customers");
            float related = cosine(query, real.embed("large companies with strong sales"));
            float unrelated = cosine(query, real.embed("pizza with pepperoni"));
            assertThat(real.getModelName()).isEqualTo("sentence-transformers/all-MiniLM-L6-v2");
            assertThat(related).isGreaterThan(0.4f);
            assertThat(unrelated).isLessThan(0.2f);
        } finally {
            real.shutdown();
        }
    }

    private static float cosine(float[] a, float[] b) {
        float dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot;
    }
}
