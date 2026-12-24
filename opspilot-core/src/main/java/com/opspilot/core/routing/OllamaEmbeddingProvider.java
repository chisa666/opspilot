package com.opspilot.core.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real neural embedding provider backed by local Ollama /api/embed (default: nomic-embed-text, 768d).
 * L2-normalizes and zero-pads vectors to 1536d so cosine similarity is mathematically identical to 768d
 * while remaining directly compatible with PostgreSQL pgvector(1536) HNSW indexes.
 *
 * Hardened in M16 to eliminate cold-cache stampedes:
 * - Singleflight coalescing (N concurrent identical queries trigger 1 HTTP request)
 * - True bounded LRU cache (access-ordered LinkedHashMap; never clears whole cache)
 * - Split timeouts (short 3s live query timeout with fast fallback; 60s startup batch timeout)
 * - Async startup warm-up to preload the model before live traffic arrives
 */
@Component
@Primary
@ConditionalOnProperty(name = "opspilot.embedding.mode", havingValue = "ollama")
public class OllamaEmbeddingProvider implements TextEmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OllamaEmbeddingProvider.class);
    private static final int DEFAULT_MAX_CACHE_SIZE = 2048;
    private static final int NATIVE_DIM = 768;

    private final ObjectMapper objectMapper;
    private final LocalSemanticEmbeddingProvider fallback;
    private final String baseUrl;
    private final String model;
    private final long queryTimeoutMs;
    private final long batchTimeoutSeconds;
    private final int maxCacheSize;
    private final HttpClient httpClient;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, float[]> lruCache;
    private final ConcurrentHashMap<String, CompletableFuture<float[]>> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean lastUsedFallback = new AtomicBoolean(false);
    private final AtomicBoolean warnedOnce = new AtomicBoolean(false);

    public OllamaEmbeddingProvider(
            ObjectMapper objectMapper,
            LocalSemanticEmbeddingProvider fallback,
            String baseUrl,
            String model
    ) {
        this(objectMapper, fallback, baseUrl, model, 3000L, 60L, DEFAULT_MAX_CACHE_SIZE);
    }

    @Autowired
    public OllamaEmbeddingProvider(
            ObjectMapper objectMapper,
            LocalSemanticEmbeddingProvider fallback,
            @Value("${opspilot.embedding.ollama-base-url:http://localhost:11434}") String baseUrl,
            @Value("${opspilot.embedding.model:nomic-embed-text}") String model,
            @Value("${opspilot.embedding.query-timeout-ms:3000}") long queryTimeoutMs,
            @Value("${opspilot.embedding.batch-timeout-seconds:60}") long batchTimeoutSeconds
    ) {
        this(objectMapper, fallback, baseUrl, model, queryTimeoutMs, batchTimeoutSeconds, DEFAULT_MAX_CACHE_SIZE);
    }

    public OllamaEmbeddingProvider(
            ObjectMapper objectMapper,
            LocalSemanticEmbeddingProvider fallback,
            String baseUrl,
            String model,
            long queryTimeoutMs,
            long batchTimeoutSeconds,
            int maxCacheSize
    ) {
        this.objectMapper = objectMapper;
        this.fallback = fallback;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.model = model;
        this.queryTimeoutMs = Math.max(100L, queryTimeoutMs);
        this.batchTimeoutSeconds = Math.max(1L, batchTimeoutSeconds);
        this.maxCacheSize = Math.max(1, maxCacheSize);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(5L, Math.max(1L, (this.queryTimeoutMs + 999L) / 1000L))))
                .build();
        this.lruCache = new LinkedHashMap<>(Math.min(256, this.maxCacheSize), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                return size() > OllamaEmbeddingProvider.this.maxCacheSize;
            }
        };
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpOnStartup() {
        Thread.ofVirtual().start(() -> {
            try {
                embed("warmup query metrics latency");
                log.info("Ollama embedding warm-up finished: provider={}", providerName());
            } catch (Exception ex) {
                log.debug("Ollama embedding warm-up skipped: {}", ex.getMessage());
            }
        });
    }

    @Override
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            return new float[LocalSemanticEmbeddingProvider.DIMENSIONS];
        }
        float[] cached = getCached(text);
        if (cached != null) {
            return cached;
        }

        // Singleflight: coalesce concurrent identical uncached queries into a single HTTP request
        CompletableFuture<float[]> created = new CompletableFuture<>();
        CompletableFuture<float[]> existing = inFlight.putIfAbsent(text, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            // Double-check cache right after becoming flight leader
            float[] rechecked = getCached(text);
            float[] result;
            if (rechecked != null) {
                result = rechecked;
            } else {
                List<float[]> fetched = fetchRemoteEmbeddings(List.of(text), Duration.ofMillis(queryTimeoutMs));
                if (fetched != null && fetched.size() == 1) {
                    result = fetched.get(0);
                    putCached(text, result);
                } else {
                    result = fallback.embed(text);
                }
            }
            created.complete(result);
            return result;
        } catch (Exception ex) {
            float[] fb = fallback.embed(text);
            created.complete(fb);
            return fb;
        } finally {
            inFlight.remove(text, created);
        }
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
            float[] hit = t.isBlank() ? new float[LocalSemanticEmbeddingProvider.DIMENSIONS] : getCached(t);
            results.add(hit);
            if (hit == null) {
                missingIndices.add(i);
                missingTexts.add(t);
            }
        }
        if (missingTexts.isEmpty()) {
            return results;
        }

        Duration timeout = missingTexts.size() == 1
                ? Duration.ofMillis(queryTimeoutMs)
                : Duration.ofSeconds(batchTimeoutSeconds);
        List<float[]> fetched = fetchRemoteEmbeddings(missingTexts, timeout);
        if (fetched != null && fetched.size() == missingTexts.size()) {
            for (int j = 0; j < missingTexts.size(); j++) {
                float[] padded = fetched.get(j);
                putCached(missingTexts.get(j), padded);
                results.set(missingIndices.get(j), padded);
            }
            return results;
        }

        for (int j = 0; j < missingTexts.size(); j++) {
            results.set(missingIndices.get(j), fallback.embed(missingTexts.get(j)));
        }
        return results;
    }

    private List<float[]> fetchRemoteEmbeddings(List<String> inputs, Duration timeout) {
        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "model", model,
                    "input", inputs
            ));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/embed"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            JsonNode embeddingsNode = objectMapper.readTree(resp.body()).path("embeddings");
            if (!embeddingsNode.isArray() || embeddingsNode.size() != inputs.size()) {
                throw new IllegalStateException("Unexpected embeddings count: " + embeddingsNode.size());
            }

            List<float[]> list = new ArrayList<>(inputs.size());
            for (int j = 0; j < inputs.size(); j++) {
                list.add(toNormalizedPadded1536(embeddingsNode.get(j)));
            }
            lastUsedFallback.set(false);
            warnedOnce.set(false);
            return list;
        } catch (Exception ex) {
            lastUsedFallback.set(true);
            if (warnedOnce.compareAndSet(false, true)) {
                log.warn("Ollama embedding ({} at {}) unavailable ({}), falling back to local hash embeddings",
                        model, baseUrl, ex.getMessage());
            }
            return null;
        }
    }

    private float[] getCached(String key) {
        synchronized (cacheLock) {
            return lruCache.get(key);
        }
    }

    private void putCached(String key, float[] vec) {
        synchronized (cacheLock) {
            lruCache.put(key, vec);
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
        synchronized (cacheLock) {
            return lruCache.size();
        }
    }

    public boolean isCached(String key) {
        synchronized (cacheLock) {
            return lruCache.containsKey(key);
        }
    }
}
