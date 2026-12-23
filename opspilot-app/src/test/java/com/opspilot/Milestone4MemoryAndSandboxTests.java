package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.core.context.ContextCompressor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone4MemoryAndSandboxTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ContextCompressor contextCompressor;

    @Test
    void seededPostmortemIsRecalledDuringInc001Run() throws Exception {
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidentId":"INC-001"}
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = objectMapper.readTree(start.getResponse().getContentAsString()).get("runId").asText();

        JsonNode paused = waitForStatus(runId, "WAITING_APPROVAL");
        assertThat(paused.get("recalledMemories").size()).isGreaterThanOrEqualTo(1);
        assertThat(paused.get("recalledMemories").toString()).contains("HikariCP");
    }

    @Test
    void memoryConflictResolutionSupersedesOlderFact() throws Exception {
        // Insert v1 fact
        MvcResult v1Res = mockMvc.perform(post("/api/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceName": "billing-service",
                                  "memoryType": "SEMANTIC",
                                  "title": "billing-service 数据库连接池配置上限",
                                  "content": "billing-service 当前生产 HikariCP 连接池最大上限为 50。"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String v1Id = objectMapper.readTree(v1Res.getResponse().getContentAsString())
                .get("savedMemory").get("memoryId").asText();

        // Insert updated v2 fact with same semantic subject/title
        MvcResult v2Res = mockMvc.perform(post("/api/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceName": "billing-service",
                                  "memoryType": "SEMANTIC",
                                  "title": "billing-service 数据库连接池配置上限",
                                  "content": "billing-service 当前生产 HikariCP 连接池最大上限已扩容为 120。"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conflictResolved").value(true))
                .andReturn();
        JsonNode v2Node = objectMapper.readTree(v2Res.getResponse().getContentAsString());
        String v2Id = v2Node.get("savedMemory").get("memoryId").asText();
        assertThat(v2Node.get("supersededMemoryIds").toString()).contains(v1Id);

        // Search must only return active v2
        MvcResult searchRes = mockMvc.perform(get("/api/memories/search")
                        .param("service", "billing-service")
                        .param("query", "HikariCP 连接池上限")
                        .param("topK", "5"))
                .andExpect(status().isOk())
                .andReturn();
        String searchBody = searchRes.getResponse().getContentAsString();
        assertThat(searchBody).contains(v2Id);
        assertThat(searchBody).doesNotContain(v1Id);
    }

    @Test
    void contextCompressorShrinksNoisyLogsAndBuildsSlidingWindow() {
        StringBuilder noisy = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            noisy.append("2026-12-23T19:00:01Z INFO [order-service] Heartbeat ok tick=healthy status=200\n");
        }
        noisy.append("2026-12-23T19:01:02Z ERROR [order-service] HikariPool-1 - Connection timeout after 3000ms\n");
        for (int i = 0; i < 50; i++) {
            noisy.append("2026-12-23T19:01:05Z INFO [order-service] Periodic cache stats refresh done\n");
        }

        var result = contextCompressor.compressToolOutput("query_error_logs", noisy.toString(), 600);
        assertThat(result.compressedChars()).isLessThanOrEqualTo(600);
        assertThat(result.savedPct()).isGreaterThan(70.0);
        assertThat(result.compressedText()).contains("HikariPool-1");

        List<ToolExecutionResult> obs = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            obs.add(ToolExecutionResult.ok("c-" + i, "tool_" + i, "summary " + i, Map.of(), 10));
        }
        var win = contextCompressor.buildWorkingContext(obs, 6);
        assertThat(win.summarizedCount()).isEqualTo(3);
        assertThat(win.keptVerbatimCount()).isEqualTo(6);
        assertThat(win.rollingSummary()).contains("tool_1").contains("tool_3");
    }

    @Test
    void sandboxAllowsBenignCommandAndBlocksDangerousPattern() throws Exception {
        mockMvc.perform(post("/api/sandbox/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"runId":"t-1","language":"sh","script":"echo opspilot-ok","timeoutSeconds":5}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.exitCode").value(0));

        mockMvc.perform(post("/api/sandbox/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"runId":"t-2","language":"sh","script":"rm -rf /","timeoutSeconds":5}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.exitCode").value(126));

        mockMvc.perform(get("/api/sandbox/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("local-mock"));
    }

    private JsonNode waitForStatus(String runId, String expected) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode state = null;
        while (Instant.now().isBefore(deadline)) {
            MvcResult res = mockMvc.perform(get("/api/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn();
            state = objectMapper.readTree(res.getResponse().getContentAsString());
            String status = state.get("status").asText();
            if (expected.equals(status) || "FAILED".equals(status)) {
                return state;
            }
            Thread.sleep(50);
        }
        return state;
    }
}
