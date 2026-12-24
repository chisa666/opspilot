package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.core.context.ContextCompressor;
import com.opspilot.core.llm.LlmResponse;
import com.opspilot.core.llm.SimulatedLlmClient;
import com.opspilot.core.routing.HybridToolRouter;
import com.opspilot.core.routing.LocalSemanticEmbeddingProvider;
import com.opspilot.core.routing.OllamaEmbeddingProvider;
import com.opspilot.core.routing.ToolRouteResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone11EmbeddingAndEvalOverhaulTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HybridToolRouter toolRouter;

    @Autowired
    private SimulatedLlmClient simulatedLlmClient;

    @Test
    void hybridToolRouterRankingsAlwaysMatchSelectedToolsAcrossAllStrategies() {
        String query = "order-service P99 latency spike HikariCP pool exhausted slow SQL";
        for (HybridToolRouter.RetrievalStrategy strategy : HybridToolRouter.RetrievalStrategy.values()) {
            ToolRouteResult res = toolRouter.route(query, 8, strategy);
            List<String> selectedNames = res.selectedTools().stream().map(ToolDescriptor::name).toList();
            List<String> rankedNames = res.rankings().stream().map(ToolRouteResult.ScoredTool::toolName).toList();
            assertThat(rankedNames)
                    .as("strategy=%s rankings must match selectedTools exactly", strategy)
                    .isEqualTo(selectedNames);
        }
    }

    @Test
    void simulatedLlmRefusesToCallToolsWhenCandidateListIsEmpty() {
        GraphState state = new GraphState("run-empty-tools", "INC-001", "order-service", "slow SQL");
        LlmResponse resp = simulatedLlmClient.planNext(state, List.of());
        assertThat(resp.finalAnswer()).isTrue();
        assertThat(resp.toolName()).isNull();
        assertThat(resp.content()).contains("缺少可用工具");
    }

    @Test
    void retrievalAblationEndpointEvaluatesAll5Strategies() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/eval/retrieval?topK=8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCases").value(30))
                .andExpect(jsonPath("$.topK").value(8))
                .andReturn();
        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode strategies = root.path("strategies");
        assertThat(strategies.size()).isGreaterThanOrEqualTo(5);
        for (JsonNode s : strategies) {
            assertThat(s.path("recallAtK").asDouble()).isBetween(0.0, 1.0);
            assertThat(s.path("precisionAtK").asDouble()).isBetween(0.0, 1.0);
            assertThat(s.path("mrr").asDouble()).isBetween(0.0, 1.0);
            assertThat(s.path("ndcgAtK").asDouble()).isBetween(0.0, 1.0);
        }
    }

    @Test
    void reliabilitySuitePassesAll6Checks() throws Exception {
        mockMvc.perform(post("/api/eval/reliability"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalChecks").value(6))
                .andExpect(jsonPath("$.passedChecks").value(6))
                .andExpect(jsonPath("$.passRatePct").value(100.0));
    }

    @Test
    void comparativeBenchmarkRunsRealFull52WithoutFormulaRunIds() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/eval/benchmark"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rep = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(rep.path("tokenSavedPct").asDouble()).isGreaterThan(30.0);
        String firstBaselineRunId = rep.path("fullTools").path("results").get(0).path("runId").asText();
        assertThat(firstBaselineRunId).startsWith("run-").doesNotStartWith("baseline-");
    }

    @Test
    void ollamaEmbeddingProviderPads768To1536CachesAndFallsBackGracefully() throws Exception {
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mock.getAddress().getPort();
        mock.createContext("/api/embed", exchange -> {
            hits.incrementAndGet();
            StringBuilder vec = new StringBuilder("[");
            for (int i = 0; i < 768; i++) {
                if (i > 0) vec.append(',');
                vec.append(i == 0 ? "3.0" : (i == 1 ? "4.0" : "0.0"));
            }
            vec.append(']');
            byte[] resp = ("{\"model\":\"nomic-embed-text\",\"embeddings\":[" + vec + "]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        mock.start();
        try {
            LocalSemanticEmbeddingProvider fallback = new LocalSemanticEmbeddingProvider();
            OllamaEmbeddingProvider provider = new OllamaEmbeddingProvider(
                    objectMapper, fallback, "http://127.0.0.1:" + port, "nomic-embed-text"
            );
            float[] v1 = provider.embed("slow SQL");
            float[] v2 = provider.embed("slow SQL");
            assertThat(v1).hasSize(1536);
            // Normalized [3, 4, 0...] -> [0.6, 0.8, 0...]
            assertThat(v1[0]).isCloseTo(0.6f, org.assertj.core.data.Offset.offset(1e-4f));
            assertThat(v1[1]).isCloseTo(0.8f, org.assertj.core.data.Offset.offset(1e-4f));
            assertThat(v1[768]).isEqualTo(0.0f);
            assertThat(hits.get()).isEqualTo(1); // Cache hit on second call!
            assertThat(v2).isEqualTo(v1);
            assertThat(provider.isUsingFallback()).isFalse();

            // Fallback check on unreachable endpoint
            OllamaEmbeddingProvider broken = new OllamaEmbeddingProvider(
                    objectMapper, fallback, "http://127.0.0.1:1", "nomic-embed-text"
            );
            float[] fb = broken.embed("Redis hotkey");
            assertThat(fb).hasSize(1536);
            assertThat(broken.isUsingFallback()).isTrue();
            assertThat(broken.providerName()).contains("fallback:local");
        } finally {
            mock.stop(0);
        }
    }
}
