package com.nexoai.ontology.core.ml;

import ai.djl.huggingface.translator.TextEmbeddingTranslatorFactory;
import ai.djl.inference.Predictor;
import ai.djl.repository.zoo.Criteria;
import ai.djl.repository.zoo.ZooModel;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * Sentence embeddings with all-MiniLM-L6-v2 (384 dimensions) on ONNX Runtime.
 *
 * The model directory comes from {@code nexo.ml.model-path}. When that is empty and
 * {@code nexo.ml.auto-download} is on, the files are fetched once at startup. Without a model
 * the service either refuses to start ({@code nexo.ml.fail-fast}) or degrades to a hash
 * embedding, which is reported under its own model name so the two are never confused.
 *
 * Embeddings are mean-pooled and L2-normalised, so cosine similarity equals the dot product.
 */
@Service
@Slf4j
public class EmbeddingService {

    static final String REAL_MODEL_NAME = "sentence-transformers/all-MiniLM-L6-v2";
    static final String FALLBACK_MODEL_NAME = "hash-fallback";
    public static final int EMBEDDING_DIMENSION = 384;

    private final MeterRegistry meterRegistry;
    private final String modelPath;
    private final boolean failFast;
    private final boolean autoDownload;

    private ZooModel<String, float[]> model;
    private Timer embedTimer;

    public EmbeddingService(MeterRegistry meterRegistry,
                            @Value("${nexo.ml.model-path:}") String modelPath,
                            @Value("${nexo.ml.fail-fast:true}") boolean failFast,
                            @Value("${nexo.ml.auto-download:false}") boolean autoDownload) {
        this.meterRegistry = meterRegistry;
        this.modelPath = modelPath;
        this.failFast = failFast;
        this.autoDownload = autoDownload;
    }

    @PostConstruct
    public void init() {
        embedTimer = Timer.builder("nexo.embedding.latency")
                .description("Time to generate a single embedding")
                .register(meterRegistry);
        try {
            Path dir = locateModel();
            model = load(dir);
            int dimension = predict("probe").length;
            if (dimension != EMBEDDING_DIMENSION) {
                throw new IllegalStateException("Unexpected embedding dimension " + dimension);
            }
            log.info("Embedding model {} loaded from {} ({} dimensions)", REAL_MODEL_NAME, dir, dimension);
        } catch (Exception | LinkageError e) {
            closeModel();
            if (failFast) {
                throw new IllegalStateException("Embedding model could not be loaded. Set "
                        + "nexo.ml.model-path to a directory with model.onnx and tokenizer.json.", e);
            }
            log.warn("Embedding model unavailable ({}). Using hash embeddings: semantic search "
                    + "returns no meaningful similarity.", e.getMessage());
        }
    }

    private Path locateModel() throws IOException {
        if (modelPath != null && !modelPath.isBlank()) {
            return EmbeddingModelFiles.requireComplete(Path.of(modelPath));
        }
        if (autoDownload) {
            return EmbeddingModelFiles.downloadInto(EmbeddingModelFiles.defaultCacheDir());
        }
        throw new IOException("nexo.ml.model-path is not set");
    }

    private static ZooModel<String, float[]> load(Path dir) throws Exception {
        return Criteria.builder()
                .setTypes(String.class, float[].class)
                .optModelPath(dir)
                .optModelName("model")
                .optEngine("OnnxRuntime")
                .optArgument("includeTokenTypes", "true")
                .optArgument("pooling", "mean")
                .optArgument("normalize", "true")
                .optArgument("truncation", "true")
                .optArgument("maxLength", "256")
                .optTranslatorFactory(new TextEmbeddingTranslatorFactory())
                .build()
                .loadModel();
    }

    public boolean isRealModelAvailable() {
        return model != null;
    }

    /** Name under which vectors of the active model are stored. */
    public String getModelName() {
        return isRealModelAvailable() ? REAL_MODEL_NAME : FALLBACK_MODEL_NAME;
    }

    /** Generates a 384-dimensional, L2-normalised embedding for the given text. */
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            return new float[EMBEDDING_DIMENSION];
        }
        meterRegistry.counter("nexo.embeddings.total").increment();
        String normalized = normalize(text);
        if (!isRealModelAvailable()) {
            meterRegistry.counter("nexo.embeddings.fallback").increment();
            return hashEmbedding(normalized);
        }
        return embedTimer.record(() -> {
            try {
                return predict(normalized);
            } catch (Exception e) {
                meterRegistry.counter("nexo.embeddings.errors").increment();
                throw new IllegalStateException("Embedding failed", e);
            }
        });
    }

    /** Predictors are not thread-safe; creating one per call is cheap compared to inference. */
    private float[] predict(String text) throws Exception {
        try (Predictor<String, float[]> predictor = model.newPredictor()) {
            return predictor.predict(text);
        }
    }

    /** @param left which properties are left out, because they identify people */
    public float[] embedObject(JsonNode properties, Predicate<String> left) {
        return embed(objectText(properties, left));
    }

    /** The text of an object that is embedded: its string and number properties. */
    public static String objectText(JsonNode properties, Predicate<String> left) {
        if (properties == null) return "";
        StringBuilder sb = new StringBuilder();
        properties.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (left.test(entry.getKey())) return;
            if (value.isString() || value.isNumber()) {
                sb.append(entry.getKey()).append(": ").append(value.asString()).append(". ");
            } else if (value.path("code").isString() && value.path("display").isString()) {   // a coded value
                sb.append(entry.getKey()).append(": ").append(value.path("display").asString()).append(". ");
            }
        });
        return sb.toString().strip();
    }

    /** Deterministic vector without semantic meaning, used only when no model is available. */
    private static float[] hashEmbedding(String text) {
        float[] embedding = new float[EMBEDDING_DIMENSION];
        String[] words = text.toLowerCase().split("\\s+");
        for (int w = 0; w < words.length; w++) {
            int hash = words[w].hashCode();
            for (int i = 0; i < 8; i++) {
                int idx = Math.floorMod(hash + i * 31 + w * 7, EMBEDDING_DIMENSION);
                embedding[idx] += 1.0f / words.length;
            }
        }
        double norm = 0;
        for (float v : embedding) norm += v * v;
        norm = Math.sqrt(norm);
        for (int i = 0; i < embedding.length; i++) embedding[i] /= (float) norm;
        return embedding;
    }

    private static String normalize(String text) {
        String trimmed = text.replaceAll("\\s+", " ").strip();
        return trimmed.substring(0, Math.min(trimmed.length(), 2000));
    }

    @PreDestroy
    public void shutdown() {
        closeModel();
    }

    private void closeModel() {
        if (model != null) {
            model.close();
            model = null;
        }
    }
}
