package com.opspilot.core.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real neural embedding provider backed by local Ollama /api/embed (default: nomic-embed-text, 768d).
 * L2-normalizes and zero-pads vectors to 1536d so cosine similarity is mathematically identical to 768d
 * while remaining directly compatible with PostgreSQL pgvector(1536) HNSW indexes.
 * Includes bounded in-memory caching and automatic graceful fallback to LocalSemanticEmbeddingProvider.
 */
@Component
@Primary
@ConditionalOnProperty(name = "opspilot.embedding.mode", havingValue = "ollama")
public class OllamaEmbeddingProvider implements TextEmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OllamaEmbeddingProvider.class);
    private static final int MAX_CACHE_SIZE = 2048;
    private static final int NATIVE_DIM = 768;

    private final ObjectMapper objectMapper;
    private final LocalSemanticEmbeddingProvider fallback;
    private final String baseUrl;
    private final String model;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, float[]> cache = new ConcurrentHashMap<>();
    private final AtomicBoolean lastUsedFallback = new AtomicBoolean(false);
    private final AtomicBoolean warnedOnce = new AtomicBoolean(false);

    public OllamaEmbeddingProvider(
            ObjectMapper objectMapper,
            LocalSemanticEmbeddingProvider fallback,
            @Value("${opspilot.embedding.ollama-base-url:http://localhost:11434}") String baseUrl,
            @Value("${opspilot.embedding.model:nomic-embed-text}") String model
    ) {
        this.objectMapper = objectMapper;
        this.fallback = fallback;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.model = model;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            return new float[LocalSemanticEmbeddingProvider.DIMENSIONS];
        }
        float[] cached = cache.get(text);
        if (cached != null) {
            return cached;
        }
        List<float[]> batch = embedBatch(List.of(text));
        return batch.isEmpty() ? new float[LocalSemanticEmbeddingProvider.DIMENSIONS] : batch.get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> results = new ArrayList<>(texts.size());
        List<Integer> missingIndices = new ArrayList<>();
        List<String> missingTexts = new ArrayList<>();

        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i) == null ? "" : texts.get(i);
            float[] hit = t.isBlank() ? new float[LocalSemanticEmbeddingProvider.DIMENSIONS] : cache.get(t);
            results.add(hit);
            if (hit == null) {
                missingIndices.add(i);
                missingTexts.add(t);
            }
        }
        if (missingTexts.isEmpty()) {
            return results;
        }

        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "model", model,
                    "input", missingTexts
            ));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/embed"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            JsonNode embeddingsNode = objectMapper.readTree(resp.body()).path("embeddings");
            if (!embeddingsNode.isArray() || embeddingsNode.size() != missingTexts.size()) {
                throw new IllegalStateException("Unexpected embeddings count: " + embeddingsNode.size());
            }

            if (cache.size() > MAX_CACHE_SIZE) {
                cache.clear();
            }
            for (int j = 0; j < missingTexts.size(); j++) {
                float[] padded = toNormalizedPadded1536(embeddingsNode.get(j));
                cache.put(missingTexts.get(j), padded);
                results.set(missingIndices.get(j), padded);
            }
            lastUsedFallback.set(false);
            warnedOnce.set(false);
            return results;
        } catch (Exception ex) {
            lastUsedFallback.set(true);
            if (warnedOnce.compareAndSet(false, true)) {
                log.warn("Ollama embedding ({} at {}) unavailable ({}), falling back to local hash embeddings",
                        model, baseUrl, ex.getMessage());
            }
            for (int j = 0; j < missingTexts.size(); j++) {
                results.set(missingIndices.get(j), fallback.embed(missingTexts.get(j)));
            }
            return results;
        }
    }

    static float[] toNormalizedPadded1536(JsonNode vecNode) {
        float[] padded = new float[LocalSemanticEmbeddingProvider.DIMENSIONS];
        int copyLen = Math.min(vecNode.size(), padded.length);
        double sumSq = 0.0;
        for (int i = 0; i < copyLen; i++) {
            float v = (float) vecNode.get(i).asDouble(0.0);
            padded[i] = v;
            sumSq += v * v;
        }
        if (sumSq > 1e-12) {
            float norm = (float) Math.sqrt(sumSq);
            for (int i = 0; i < copyLen; i++) {
                padded[i] /= norm;
            }
        }
        return padded;
    }

    @Override
    public int nativeDimensions() {
        return NATIVE_DIM;
    }

    @Override
    public String providerName() {
        String base = "ollama:" + model + "(" + NATIVE_DIM + "d->1536d)";
        return lastUsedFallback.get() ? base + "[fallback:local]" : base;
    }

    public boolean isUsingFallback() {
        return lastUsedFallback.get();
    }

    public int cacheSize() {
        return cache.size();
    }
}
