package com.opspilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.core.routing.LocalSemanticEmbeddingProvider;
import com.opspilot.core.routing.OllamaEmbeddingProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class Milestone16EmbeddingSingleflightAndLruTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void concurrentIdenticalQueriesCoalesceIntoSingleOllamaHttpCall() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer mock = createMockEmbedServer(150L, hits);
        try {
            int port = mock.getAddress().getPort();
            OllamaEmbeddingProvider provider = new OllamaEmbeddingProvider(
                    objectMapper, new LocalSemanticEmbeddingProvider(),
                    "http://127.0.0.1:" + port, "nomic-embed-text", 3000L, 60L, 2048
            );

            int threads = 30;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<float[]>> futures = new ArrayList<>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return provider.embed("slow SQL alert concurrent stampede test");
                    }));
                }
                start.countDown();
                float[] first = futures.get(0).get();
                for (Future<float[]> f : futures) {
                    assertThat(f.get()).isEqualTo(first);
                }
            }
            assertThat(hits.get()).isEqualTo(1);
            assertThat(provider.isUsingFallback()).isFalse();
        } finally {
            mock.stop(0);
        }
    }

    @Test
    void slowOllamaSingleQueryFailsFastToLocalFallbackWithinShortTimeout() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer mock = createMockEmbedServer(2000L, hits);
        try {
            int port = mock.getAddress().getPort();
            OllamaEmbeddingProvider provider = new OllamaEmbeddingProvider(
                    objectMapper, new LocalSemanticEmbeddingProvider(),
                    "http://127.0.0.1:" + port, "nomic-embed-text", 250L, 60L, 2048
            );

            long t0 = System.currentTimeMillis();
            float[] vec = provider.embed("slow endpoint timeout fallback test");
            long elapsed = System.currentTimeMillis() - t0;

            assertThat(vec).hasSize(1536);
            assertThat(elapsed).isLessThan(1200L);
            assertThat(provider.isUsingFallback()).isTrue();
        } finally {
            mock.stop(0);
        }
    }

    @Test
    void boundedLruEvictsOldestInsteadOfClearingWholeCache() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer mock = createMockEmbedServer(0L, hits);
        try {
            int port = mock.getAddress().getPort();
            OllamaEmbeddingProvider provider = new OllamaEmbeddingProvider(
                    objectMapper, new LocalSemanticEmbeddingProvider(),
                    "http://127.0.0.1:" + port, "nomic-embed-text", 3000L, 60L, 3
            );

            provider.embed("q1");
            provider.embed("q2");
            provider.embed("q3");
            assertThat(provider.cacheSize()).isEqualTo(3);

            // Touch q1 so q2 becomes least-recently-used
            provider.embed("q1");
            // Insert q4 -> should evict ONLY q2, keeping q1, q3, q4
            provider.embed("q4");

            assertThat(provider.cacheSize()).isEqualTo(3);
            assertThat(provider.isCached("q2")).isFalse();
            assertThat(provider.isCached("q1")).isTrue();
            assertThat(provider.isCached("q3")).isTrue();
            assertThat(provider.isCached("q4")).isTrue();
        } finally {
            mock.stop(0);
        }
    }

    private HttpServer createMockEmbedServer(long delayMs, AtomicInteger hits) throws Exception {
        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mock.createContext("/api/embed", exchange -> {
            hits.incrementAndGet();
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            StringBuilder vec = new StringBuilder("[");
            for (int i = 0; i < 768; i++) {
                if (i > 0) vec.append(',');
                vec.append(i == 0 ? "3.0" : (i == 1 ? "4.0" : "0.0"));
            }
            vec.append(']');
            byte[] resp = ("{\"model\":\"nomic-embed-text\",\"embeddings\":[" + vec + "]}").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            } catch (Exception ignored) {
            }
        });
        mock.start();
        return mock;
    }
}
