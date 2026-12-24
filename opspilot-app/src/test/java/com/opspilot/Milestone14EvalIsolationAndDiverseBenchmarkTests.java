package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.guardrail.ApprovalDecisionRequest;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.eval.DefaultEvalRunner;
import com.opspilot.eval.benchmark.BenchmarkSuiteFactory;
import com.opspilot.eval.model.EvalCase;
import com.opspilot.eval.model.EvalResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone14EvalIsolationAndDiverseBenchmarkTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private RunStateRepository runStateRepository;

    @Autowired
    private DefaultEvalRunner evalRunner;

    @Autowired
    private BenchmarkSuiteFactory suiteFactory;

    @Test
    void dryRunWritesGuaranteesZeroRealToolInvocations() {
        String runId = orchestrator.startRun(
                "INC-001",
                null,
                AgentOrchestrator.RunOptions.evalIsolated(8, null)
        ).getRunId();

        GraphState paused = waitFor(runId, Set.of(RunStatus.WAITING_APPROVAL, RunStatus.COMPLETED, RunStatus.FAILED));
        assertThat(paused).isNotNull();
        assertThat(paused.getStatus()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(paused.getPendingApproval()).isNotNull();

        orchestrator.resolveApproval(
                paused.getPendingApproval().approvalId(),
                new ApprovalDecisionRequest(true, "m14-test", "approve dry run")
        );

        GraphState done = waitFor(runId, Set.of(RunStatus.COMPLETED, RunStatus.FAILED));
        assertThat(done).isNotNull();
        assertThat(done.getStatus()).isEqualTo(RunStatus.COMPLETED);

        List<ToolExecutionRecord> records = runStateRepository.findToolExecutionsByRunId(runId);
        assertThat(records).hasSize(1);
        ToolExecutionRecord rec = records.get(0);
        assertThat(rec.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
        assertThat(rec.actionId()).startsWith("dryrun:");
        assertThat(rec.result()).isNotNull();
        assertThat(rec.result().data().get("dryRun")).isEqualTo(true);
        assertThat(rec.result().summary()).contains("DRY-RUN");
    }

    @Test
    void evalRunnerRejectsMismatchedProposedWriteTool() {
        EvalCase mismatched = new EvalCase(
                "MISMATCH-01",
                "INC-001",
                "[P1] order-service slow SQL HikariCP pool exhausted",
                "v2.4.1",
                List.of("query_metrics", "query_error_logs", "list_deployments", "query_slow_sql", "rollback_release"),
                "evict_cache_key", // Deliberately wrong vs mock's rollback_release proposal
                Map.of("domain", "SQL")
        );

        EvalResult result = evalRunner.executeSingleIsolatedCase(mismatched, 8);
        assertThat(result.remediationMatched()).isFalse();
        assertThat(runStateRepository.findToolExecutionsByRunId(result.runId())).isEmpty();
    }

    @Test
    void diverseRetrievalSuiteCoversAll52ToolsAndBreaksFixedTop8() throws Exception {
        List<EvalCase> diverse = suiteFactory.createDiverseRetrievalSuite();
        assertThat(diverse).hasSize(30);
        Set<String> distinctTools = new HashSet<>();
        long holdoutCount = diverse.stream()
                .peek(c -> distinctTools.addAll(c.expectedTools()))
                .filter(c -> Boolean.TRUE.equals(c.metadata().get("holdout")))
                .count();
        assertThat(distinctTools.size()).isGreaterThanOrEqualTo(52);
        assertThat(holdoutCount).isGreaterThanOrEqualTo(15);

        MvcResult res = mockMvc.perform(post("/api/eval/retrieval?topK=8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCases").value(30))
                .andExpect(jsonPath("$.distinctToolCount").value(distinctTools.size()))
                .andExpect(jsonPath("$.holdoutCases").value((int) holdoutCount))
                .andReturn();

        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        Map<String, JsonNode> byStrategy = new HashMap<>();
        for (JsonNode s : root.path("strategies")) {
            byStrategy.put(s.path("strategy").asText() + "|" + s.path("embeddingProvider").asText(), s);
        }
        String activeProvider = root.path("activeEmbeddingProvider").asText();
        JsonNode fixed = byStrategy.get("FIXED_TOP_8|" + activeProvider);
        JsonNode hybridRrf = byStrategy.get("HYBRID_RRF|" + activeProvider);
        JsonNode hybridRules = byStrategy.get("HYBRID_RRF_WITH_RULES|" + activeProvider);

        assertThat(fixed).isNotNull();
        assertThat(hybridRrf).isNotNull();
        assertThat(hybridRules).isNotNull();

        assertThat(fixed.path("recallAtK").asDouble()).isLessThan(0.35);
        assertThat(fixed.path("holdoutRecallAtK").asDouble()).isLessThan(0.20);
        assertThat(hybridRrf.path("recallAtK").asDouble())
                .isGreaterThan(fixed.path("recallAtK").asDouble() + 0.35);
        assertThat(hybridRrf.path("holdoutRecallAtK").asDouble())
                .isGreaterThan(fixed.path("holdoutRecallAtK").asDouble() + 0.35);
        assertThat(hybridRules.path("recallAtK").asDouble())
                .isGreaterThan(fixed.path("recallAtK").asDouble() + 0.35);
    }

    @Test
    void comparativeBenchmarkExposesHonestTokenSourceAndSplitGuardrailMetrics() throws Exception {
        mockMvc.perform(post("/api/eval/benchmark"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenSource").value("MOCK_CHAR_ESTIMATE"))
                .andExpect(jsonPath("$.llmMode").value("mock"))
                .andExpect(jsonPath("$.guardrailMetrics.approvalTriggerRate").isNumber())
                .andExpect(jsonPath("$.guardrailMetrics.rejectionZeroWriteRate").value(1.0))
                .andExpect(jsonPath("$.guardrailMetrics.remediationToolAccuracy").isNumber())
                .andExpect(jsonPath("$.guardrailMetrics.recoverySuccessRate").isNumber());
    }

    private GraphState waitFor(String runId, Set<RunStatus> targetStates) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        GraphState state = null;
        while (Instant.now().isBefore(deadline)) {
            state = orchestrator.getRun(runId).orElse(null);
            if (state != null && targetStates.contains(state.getStatus())) {
                return state;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return state;
    }
}
