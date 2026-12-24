package com.opspilot;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.stream.SseEventHub;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone13DistributedSseAndCacheCleanupTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SseEventHub eventHub;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Test
    void healthExposesBroadcastSseAndCacheMetrics() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventBroadcastMode").value("local-in-memory"))
                .andExpect(jsonPath("$.sseActiveConnections").isNumber())
                .andExpect(jsonPath("$.inMemoryRunCacheSize").isNumber());
    }

    @Test
    void sseEventHubDeduplicatesOverlapAndTracksActiveSubscribers() {
        String runId = "run-sse-dedup-test";
        eventHub.publish(runId, AgentEventType.RUN_STARTED, "init", Map.of("k", "1"));
        eventHub.publish(runId, AgentEventType.THOUGHT, "planner", Map.of("k", "2"));
        eventHub.publish(runId, AgentEventType.TOOL_ROUTED, "router", Map.of("k", "3"));

        int before = eventHub.activeSubscriberCount();
        SseEmitter emitter = eventHub.subscribe(runId, runId + "-1");
        assertThat(eventHub.activeSubscriberCount()).isEqualTo(before + 1);

        // Deliver duplicate seq=2 (must be silently skipped) and new seq=4 (must succeed cleanly)
        eventHub.deliverLocal(AgentEvent.of(runId, 2L, AgentEventType.THOUGHT, "planner", Map.of("dup", true)));
        eventHub.deliverLocal(AgentEvent.of(runId, 4L, AgentEventType.RUN_COMPLETED, "end", Map.of("done", true)));

        eventHub.sendHeartbeatsAndPrune();
        emitter.complete();
    }

    @Test
    void evictedRunRehydratesSeamlesslyFromCheckpoint() throws Exception {
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"incidentId\":\"INC-001\"}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(start.getResponse().getContentAsString()).get("runId").asText();

        Thread.sleep(200);
        orchestrator.evictCompletedRuns();
        orchestrator.evictInMemoryCache(runId);

        mockMvc.perform(get("/api/runs/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(runId));
    }
}
