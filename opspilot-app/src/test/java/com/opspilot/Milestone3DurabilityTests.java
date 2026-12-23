package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.AgentEvent;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.stream.SseEventHub;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone3DurabilityTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private SseEventHub eventHub;

    @Test
    void healthReportsPersistenceAndStreamBackends() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.persistenceBackend").value("h2"))
                .andExpect(jsonPath("$.streamBackend").value("in-memory"));
    }

    @Test
    void simulatedCrashAndRestartRehydratesFromDbCheckpointAndCompletes() throws Exception {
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

        // Verify checkpoints were persisted before eviction
        MvcResult cpRes = mockMvc.perform(get("/api/runs/" + runId + "/checkpoints"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode checkpoints = objectMapper.readTree(cpRes.getResponse().getContentAsString());
        assertThat(checkpoints.size()).isGreaterThanOrEqualTo(6);

        // Simulate JVM crash / restart: wipe all in-memory state for this run
        orchestrator.evictInMemoryCache(runId);

        // GET must seamlessly rehydrate from DB checkpoint
        mockMvc.perform(get("/api/runs/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WAITING_APPROVAL"))
                .andExpect(jsonPath("$.pendingApproval.approvalId").value(approvalId));

        // Approve after restart -> orchestrator rehydrates state, executes rollback_release, completes
        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"reviewer":"sre-restart-test","comment":"resumed after crash"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        JsonNode done = waitForStatus(runId, "COMPLETED");
        assertThat(done.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.get("finalReport").asText()).contains("rollback_release");

        // Verify recent runs API lists it
        MvcResult listRes = mockMvc.perform(get("/api/runs?limit=20"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(listRes.getResponse().getContentAsString()).contains(runId);

        // Verify Last-Event-ID replay strictly returns sequence > 3
        List<AgentEvent> replayed = eventHub.readAfter(runId, runId + "-3");
        assertThat(replayed).isNotEmpty();
        assertThat(replayed).allSatisfy(evt -> assertThat(evt.sequence()).isGreaterThan(3L));

        mockMvc.perform(get("/api/runs/" + runId + "/events")
                        .header("Last-Event-ID", runId + "-3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(replayed.size()));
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
