package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.core.guardrail.IdempotencyAndLockService;
import com.opspilot.core.guardrail.ToolArgumentValidator;
import com.opspilot.core.routing.HybridToolRouter;
import com.opspilot.core.routing.ToolRouteResult;
import com.opspilot.mcp.tool.OpsToolRegistry;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone2GovernanceTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HybridToolRouter toolRouter;

    @Autowired
    private OpsToolRegistry toolRegistry;

    @Autowired
    private ToolArgumentValidator validator;

    @Autowired
    private IdempotencyAndLockService lockService;

    @Test
    void hybridToolRouterRecallsCoreToolsAndSavesOver75PctTokens() {
        ToolRouteResult result = toolRouter.route("order-service P99 延迟 慢SQL 连接池 HikariCP 500 错误率", 8);

        assertThat(result.totalToolCount()).isEqualTo(52);
        assertThat(result.selectedToolCount()).isEqualTo(8);
        assertThat(result.tokenSavedPct()).isGreaterThanOrEqualTo(75.0);

        List<String> selectedNames = result.selectedTools().stream()
                .map(t -> t.name()).toList();
        assertThat(selectedNames).contains("query_metrics", "query_error_logs", "query_slow_sql", "rollback_release");
    }

    @Test
    void routeApiReturnsValidBreakdown() throws Exception {
        mockMvc.perform(get("/api/tools/route")
                        .param("query", "gateway-service 429 限流 threshold")
                        .param("topK", "8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalToolCount").value(52))
                .andExpect(jsonPath("$.selectedToolCount").value(8))
                .andExpect(jsonPath("$.tokenSavedPct").isNumber());
    }

    @Test
    void toolArgumentValidatorRejectsMissingHighRiskArgsAndBadTypes() {
        var rollback = toolRegistry.findByName("rollback_release").orElseThrow().descriptor();
        var missing = validator.validate(rollback, Map.of("service", "order-service"));
        assertThat(missing.ok()).isFalse();
        assertThat(missing.errorMessage()).contains("targetVersion");

        var rateLimit = toolRegistry.findByName("update_rate_limit").orElseThrow().descriptor();
        var badInt = validator.validate(rateLimit, Map.of(
                "service", "gateway-service", "resource", "global-api", "qpsLimit", "not-a-number"));
        assertThat(badInt.ok()).isFalse();
        assertThat(badInt.errorMessage()).contains("qpsLimit");
    }

    @Test
    void distributedLockAndIdempotencyCachePreventDuplicateWork() {
        String key = "test-lock-" + System.nanoTime();
        assertThat(lockService.tryAcquireLock(key, "owner-1", Duration.ofSeconds(10))).isTrue();
        assertThat(lockService.tryAcquireLock(key, "owner-2", Duration.ofSeconds(10))).isFalse();

        // Wrong owner cannot release
        lockService.releaseLock(key, "owner-2");
        assertThat(lockService.tryAcquireLock(key, "owner-3", Duration.ofSeconds(10))).isFalse();

        // Right owner releases
        lockService.releaseLock(key, "owner-1");
        assertThat(lockService.tryAcquireLock(key, "owner-3", Duration.ofSeconds(10))).isTrue();
        lockService.releaseLock(key, "owner-3");

        String idemKey = "idem-" + System.nanoTime();
        ToolExecutionResult cached = ToolExecutionResult.ok("c-1", "rollback_release", "done", Map.of(), 10);
        lockService.storeIdempotentResult(idemKey, cached, Duration.ofMinutes(5));
        assertThat(lockService.getCachedIdempotentResult(idemKey)).contains(cached);
    }

    @Test
    void doubleApprovalDecisionReturns409Conflict() throws Exception {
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
                                {"approved":true,"reviewer":"alice","comment":"first"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"reviewer":"bob","comment":"duplicate"}
                                """))
                .andExpect(status().isConflict());

        JsonNode done = waitForStatus(runId, "COMPLETED");
        assertThat(done.get("status").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void hitlRejectSkipsMutationAndProducesSafeReportForInc005() throws Exception {
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidentId":"INC-005"}
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = objectMapper.readTree(start.getResponse().getContentAsString()).get("runId").asText();

        JsonNode paused = waitForStatus(runId, "WAITING_APPROVAL");
        assertThat(paused.get("pendingApproval").get("toolName").asText()).isEqualTo("update_rate_limit");
        String approvalId = paused.get("pendingApproval").get("approvalId").asText();

        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":false,"reviewer":"sre-bob","comment":"manual change only"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        JsonNode done = waitForStatus(runId, "COMPLETED");
        assertThat(done.get("status").asText()).isEqualTo("COMPLETED");
        String report = done.get("finalReport").asText();
        assertThat(report).contains("未执行变更（人工审批拒绝）");
        assertThat(report).contains("update_rate_limit");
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
