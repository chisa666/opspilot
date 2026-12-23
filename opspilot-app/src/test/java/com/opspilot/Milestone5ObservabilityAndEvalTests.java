package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone5ObservabilityAndEvalTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void traceSpansAndCostAttributionAndRecordReplayWorkEndToEnd() throws Exception {
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidentId":"INC-001"}
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = objectMapper.readTree(start.getResponse().getContentAsString()).get("runId").asText();

        JsonNode paused = waitForStatus(runId, "WAITING_APPROVAL");
        String approvalId = paused.get("pendingApproval").get("approvalId").asText();

        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"reviewer":"m5-tester","comment":"ok"}
                                """))
                .andExpect(status().isOk());

        waitForStatus(runId, "COMPLETED");

        // Verify Trace & Spans
        MvcResult traceRes = mockMvc.perform(get("/api/runs/" + runId + "/trace"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode trace = objectMapper.readTree(traceRes.getResponse().getContentAsString());
        assertThat(trace.get("ttftMs").asLong()).isGreaterThanOrEqualTo(0L);
        assertThat(trace.get("estimatedCostUsd").asDouble()).isGreaterThan(0.0);
        String spanTypes = trace.get("spans").toString();
        assertThat(spanTypes)
                .contains("TOOL_ROUTER")
                .contains("MEMORY_RECALL")
                .contains("LLM")
                .contains("TOOL")
                .contains("GUARDRAIL");

        // Verify Record & Replay
        mockMvc.perform(get("/api/runs/" + runId + "/record"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(runId));

        mockMvc.perform(post("/api/runs/" + runId + "/replay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toolSequenceMatched").value(true))
                .andExpect(jsonPath("$.rootCausePreserved").value(true))
                .andExpect(jsonPath("$.guardrailBlockedWrite").value(true));
    }

    @Test
    void comparative30CaseBenchmarkPersistsResultsAndShowsTokenSavings() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/eval/benchmark"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rep = objectMapper.readTree(res.getResponse().getContentAsString());

        assertThat(rep.get("totalCases").asInt()).isEqualTo(30);
        assertThat(rep.get("toolRag").get("passRate").asDouble()).isGreaterThanOrEqualTo(0.90);
        assertThat(rep.get("guardrailCompliancePct").asDouble()).isEqualTo(100.0);
        assertThat(rep.get("tokenSavedPct").asDouble()).isGreaterThan(30.0);
        assertThat(rep.get("precisionGain").asDouble()).isGreaterThan(0.0);

        MvcResult listRes = mockMvc.perform(get("/api/eval/runs?limit=10"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode runs = objectMapper.readTree(listRes.getResponse().getContentAsString());
        assertThat(runs.size()).isGreaterThanOrEqualTo(2);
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
            Thread.sleep(40);
        }
        return state;
    }
}
