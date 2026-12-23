package com.opspilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.core.llm.DynamicByokLlmClient;
import com.opspilot.core.llm.LlmOverride;
import com.opspilot.core.llm.LlmRoutingConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone8MultiProviderFailoverTests {

    private static HttpServer primaryMock;
    private static HttpServer backupMock;
    private static int primaryPort;
    private static int backupPort;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DynamicByokLlmClient byokLlmClient;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startMockServers() throws IOException {
        primaryMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primaryPort = primaryMock.getAddress().getPort();
        primaryMock.createContext("/v1/chat/completions", exchange -> {
            byte[] resp = "{\"error\":{\"message\":\"rate limit exceeded\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        primaryMock.start();

        backupMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backupPort = backupMock.getAddress().getPort();
        backupMock.createContext("/v1/models", exchange -> {
            String json = """
                    {"object":"list","data":[
                      {"id":"relay-model-b"},
                      {"id":"relay-model-a"},
                      {"id":"relay-model-a"}
                    ]}
                    """;
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        backupMock.createContext("/v1/chat/completions", exchange -> {
            String json = """
                    {
                      "choices":[{
                        "message":{
                          "role":"assistant",
                          "content":"{\\"thought\\":\\"backup handled\\",\\"finalAnswer\\":true,\\"content\\":\\"OK from backup relay\\"}"
                        }
                      }],
                      "usage":{"prompt_tokens":12,"completion_tokens":8}
                    }
                    """;
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        backupMock.start();
    }

    @AfterAll
    static void stopMockServers() {
        if (primaryMock != null) {
            primaryMock.stop(0);
        }
        if (backupMock != null) {
            backupMock.stop(0);
        }
    }

    @Test
    void normalizeModelsUrlHandlesAllFormats() {
        assertThat(DynamicByokLlmClient.normalizeModelsUrl("https://api.deepseek.com"))
                .isEqualTo("https://api.deepseek.com/v1/models");
        assertThat(DynamicByokLlmClient.normalizeModelsUrl("https://relay.example.com/v1/"))
                .isEqualTo("https://relay.example.com/v1/models");
        assertThat(DynamicByokLlmClient.normalizeModelsUrl("https://relay.example.com/v1/chat/completions"))
                .isEqualTo("https://relay.example.com/v1/models");
    }

    @Test
    void modelsEndpointFetchesAndDeduplicatesFromOpenAiCompatibleRelay() throws Exception {
        mockMvc.perform(post("/api/llm/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseUrl":"http://127.0.0.1:%d","apiKey":"sk-mock-key"}
                                """.formatted(backupPort)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.models[0]").value("relay-model-a"))
                .andExpect(jsonPath("$.models[1]").value("relay-model-b"));
    }

    @Test
    void failoverSwitchesFromRateLimitedPrimaryToBackupRelayWithoutLeakingSecrets() {
        String primarySecret = "sk-primary-secret-1111";
        String backupSecret = "sk-backup-secret-2222";
        LlmRoutingConfig routing = new LlmRoutingConfig("aggregate-failover", List.of(
                new LlmOverride("PrimarySite", "http://127.0.0.1:" + primaryPort, primarySecret, "primary-m"),
                new LlmOverride("BackupRelay", "http://127.0.0.1:" + backupPort, backupSecret, "backup-m")
        ));

        GraphState state = new GraphState("run-m8-test", "INC-001", "order-service", "Test failover");
        DynamicByokLlmClient.FailoverCallResult result = byokLlmClient.planNextWithFailover(state, List.of(), routing);

        assertThat(result.usedProvider()).isEqualTo("BackupRelay");
        assertThat(result.usedModel()).isEqualTo("backup-m");
        assertThat(result.attemptedCount()).isEqualTo(2);
        assertThat(result.response().finalAnswer()).isTrue();
        assertThat(result.response().content()).contains("backup relay");
        assertThat(result.failedProviders().toString())
                .contains("PrimarySite")
                .contains("429")
                .doesNotContain(primarySecret)
                .doesNotContain(backupSecret);
        assertThat(routing.toString()).doesNotContain(primarySecret).doesNotContain(backupSecret);
    }

    @Test
    void startRunWithAggregateRoutingNeverPersistsApiKeysAndEmitsFailoverEvent() throws Exception {
        String secret1 = "sk-agg-secret-alpha-7777";
        String secret2 = "sk-agg-secret-beta-8888";
        String payload = """
                {
                  "incidentId": "INC-001",
                  "llmRouting": {
                    "routingMode": "aggregate-failover",
                    "endpoints": [
                      {"providerName":"Primary429","baseUrl":"http://127.0.0.1:%d","apiKey":"%s","model":"p-model"},
                      {"providerName":"BackupRelay","baseUrl":"http://127.0.0.1:%d","apiKey":"%s","model":"b-model"}
                    ]
                  }
                }
                """.formatted(primaryPort, secret1, backupPort, secret2);

        MvcResult started = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.llmMode").value("aggregate(2 endpoints)"))
                .andReturn();

        String startBody = started.getResponse().getContentAsString();
        assertThat(startBody).doesNotContain(secret1).doesNotContain(secret2);
        String runId = objectMapper.readTree(startBody).get("runId").asText();

        // Wait briefly for virtual thread to finish mock failover
        String status = "";
        for (int i = 0; i < 40; i++) {
            String runJson = mockMvc.perform(get("/api/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            status = objectMapper.readTree(runJson).get("status").asText();
            if ("COMPLETED".equals(status) || "FAILED".equals(status)) {
                assertThat(runJson).doesNotContain(secret1).doesNotContain(secret2);
                break;
            }
            Thread.sleep(100);
        }
        assertThat(status).isEqualTo("COMPLETED");

        String cpJson = mockMvc.perform(get("/api/runs/" + runId + "/checkpoints"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(cpJson).doesNotContain(secret1).doesNotContain(secret2);

        String eventsJson = mockMvc.perform(get("/api/runs/" + runId + "/events"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(eventsJson)
                .contains("llm_failover")
                .contains("BackupRelay")
                .doesNotContain(secret1)
                .doesNotContain(secret2);
    }
}
