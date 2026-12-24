package com.opspilot;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.engine.PostRemediationVerifier;
import com.opspilot.core.guardrail.DurableWriteToolExecutor;
import com.opspilot.core.guardrail.IdempotencyAndLockService;
import com.opspilot.core.guardrail.ToolExecutionReconciler;
import com.opspilot.core.live.ChaosLabService;
import com.opspilot.core.live.ThreadPoolChaosTargetService;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;
import com.opspilot.mcp.tool.OpsTool;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone17ConsistencyAndSymptomEvalTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private RunStateRepository repository;

    @Autowired
    private IdempotencyAndLockService lockService;

    @Autowired
    private ToolExecutionReconciler reconciler;

    @Autowired
    private ChaosLabService chaosLabService;

    @Autowired
    private ThreadPoolChaosTargetService threadPoolTarget;

    @Autowired
    private SimulatedIncidentStore incidentStore;

    @Test
    void failedRunRecoveryPreservesDryRunIsolationAndMissingConfigFailsClosed() throws Exception {
        // 1. Persisted runConfig with dryRunWrites=true survives volatile runOptionsMap clearing
        GraphState evalState = new GraphState("run-iso-" + UUID.randomUUID().toString().substring(0, 8),
                "INC-001", "order-service", "eval isolation after fail");
        evalState.setRunConfig(Map.of("topK", 8, "disableMemoryRecall", true, "disableMemoryWrite", true, "dryRunWrites", true));

        java.lang.reflect.Method resolveMethod = AgentOrchestrator.class.getDeclaredMethod("resolveDryRunWrites", GraphState.class);
        resolveMethod.setAccessible(true);
        assertThat((boolean) resolveMethod.invoke(orchestrator, evalState)).isTrue();

        // 2. Missing runConfig and missing runOptionsMap MUST fail closed (dryRun=true)
        GraphState missingCfgState = new GraphState("run-nocfg-" + UUID.randomUUID().toString().substring(0, 8),
                "INC-001", "order-service", "missing config test");
        assertThat((boolean) resolveMethod.invoke(orchestrator, missingCfgState)).isTrue();

        // 3. Explicit runConfig dryRunWrites=false allows real writes
        GraphState prodState = new GraphState("run-prod-" + UUID.randomUUID().toString().substring(0, 8),
                "INC-001", "order-service", "prod write test");
        prodState.setRunConfig(Map.of("dryRunWrites", false));
        assertThat((boolean) resolveMethod.invoke(orchestrator, prodState)).isFalse();
    }

    @Test
    void longRunningExecutionExceeding2xLeaseRefreshesDbHeartbeatAndAvoidsFalseUnknown() throws Exception {
        String runId = "run-hb-" + UUID.randomUUID().toString().substring(0, 8);
        repository.upsertRun(new GraphState(runId, "INC-001", "order-service", "heartbeat test"));

        String toolName = "slow_write_hb_" + UUID.randomUUID().toString().substring(0, 6);
        OpsToolRegistry registry = new OpsToolRegistry(incidentStore);
        registry.register(slowTool(toolName, 2200L, null, null));
        DurableWriteToolExecutor shortLeaseExecutor = new DurableWriteToolExecutor(
                repository, lockService, registry, reconciler, 0L, 1L
        );

        String idempKey = runId + ":" + toolName + ":hb";
        ApprovalRequest approval = new ApprovalRequest(
                "apr-" + UUID.randomUUID().toString().substring(0, 8),
                runId, null, toolName, Map.of("k", "v"),
                ToolRiskLevel.HIGH_RISK_WRITE, "long exec test", idempKey, "APPROVED", Instant.now()
        );

        AtomicBoolean sweptAny = new AtomicBoolean(false);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ToolExecutionResult> execFuture = pool.submit(() ->
                    shortLeaseExecutor.executeProtectedWrite("call-hb", approval, false)
            );
            // Wait 1.4s (> 1s lease TTL) and run stale EXECUTING sweeper with 1.1s cutoff
            Thread.sleep(1400L);
            int marked = repository.markStaleExecutingAsUnknown(Instant.now().minusMillis(1100L));
            if (marked > 0) {
                // Only count records belonging to this test run
                boolean mineSwept = repository.findToolExecutionsByRunId(runId).stream()
                        .anyMatch(r -> r.status() == ToolExecutionStatus.UNKNOWN);
                sweptAny.set(mineSwept);
            }
            ToolExecutionResult result = execFuture.get(10, TimeUnit.SECONDS);
            assertThat(result.success()).isTrue();
            assertThat(sweptAny.get()).isFalse();
        }

        ToolExecutionRecord rec = repository.findToolExecutionByIdempotencyKey(idempKey).orElseThrow();
        assertThat(rec.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
        assertThat(lockService.getCachedIdempotentResult(idempKey)).isPresent();
    }

    @Test
    void externalReconciliationToUnknownDuringExecutionBlocksCacheOverwrite() throws Exception {
        String runId = "run-race-" + UUID.randomUUID().toString().substring(0, 8);
        repository.upsertRun(new GraphState(runId, "INC-001", "order-service", "race unknown test"));

        String toolName = "slow_write_race_" + UUID.randomUUID().toString().substring(0, 6);
        CountDownLatch enteredTool = new CountDownLatch(1);
        CountDownLatch proceedTool = new CountDownLatch(1);
        OpsToolRegistry registry = new OpsToolRegistry(incidentStore);
        registry.register(slowTool(toolName, 0L, enteredTool, proceedTool));
        DurableWriteToolExecutor executor = new DurableWriteToolExecutor(
                repository, lockService, registry, reconciler, 0L, 10L
        );

        String idempKey = runId + ":" + toolName + ":race";
        ApprovalRequest approval = new ApprovalRequest(
                "apr-" + UUID.randomUUID().toString().substring(0, 8),
                runId, null, toolName, Map.of("k", "race"),
                ToolRiskLevel.HIGH_RISK_WRITE, "race test", idempKey, "APPROVED", Instant.now()
        );

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ToolExecutionResult> execFuture = pool.submit(() ->
                    executor.executeProtectedWrite("call-race", approval, false)
            );
            assertThat(enteredTool.await(5, TimeUnit.SECONDS)).isTrue();

            // Simulate external sweeper/reconciler moving EXECUTING -> UNKNOWN mid-flight
            ToolExecutionRecord active = repository.findToolExecutionByIdempotencyKey(idempKey).orElseThrow();
            boolean forced = repository.transitionToolExecutionStatus(
                    active.executionId(), ToolExecutionStatus.EXECUTING, ToolExecutionStatus.UNKNOWN,
                    null, "forced unknown", "simulated mid-flight sweep", false
            );
            assertThat(forced).isTrue();

            proceedTool.countDown();
            ToolExecutionResult result = execFuture.get(5, TimeUnit.SECONDS);

            assertThat(result.success()).isFalse();
            assertThat(result.summary()).contains("拒绝覆盖缓存");
            ToolExecutionRecord after = repository.findToolExecutionByIdempotencyKey(idempKey).orElseThrow();
            assertThat(after.status()).isEqualTo(ToolExecutionStatus.UNKNOWN);
            assertThat(lockService.getCachedIdempotentResult(idempKey)).isEmpty();
        }
    }

    @Test
    void recoveryVerifierDistinguishesSimulatedMitigatedAndRecovered() {
        ApprovalRequest approval = new ApprovalRequest(
                "apr-ver", "run-ver", null, "toggle_circuit_breaker",
                Map.of("state", "OPEN"), ToolRiskLevel.HIGH_RISK_WRITE, "test", "k-ver", "APPROVED", Instant.now()
        );
        ToolExecutionResult ok = ToolExecutionResult.ok("c1", "toggle_circuit_breaker", "ok", Map.of(), 10L);

        PostRemediationVerifier simulatedVerifier = new PostRemediationVerifier(chaosLabService, "simulated");
        assertThat(simulatedVerifier.verify(approval, ok, false).status()).isEqualTo("SIMULATED");
        assertThat(simulatedVerifier.verify(approval, ok, true).status()).isEqualTo("SIMULATED");

        PostRemediationVerifier liveVerifier = new PostRemediationVerifier(chaosLabService, "live");
        assertThat(liveVerifier.verify(approval, ok, true).status()).isEqualTo("SIMULATED");

        try {
            threadPoolTarget.applyCircuitBreaker("OPEN");
            PostRemediationVerifier.VerificationOutcome mitigated = liveVerifier.verify(approval, ok, false);
            assertThat(mitigated.status()).isEqualTo("MITIGATED");

            threadPoolTarget.applyCircuitBreaker("CLOSED");
            PostRemediationVerifier.VerificationOutcome recovered = liveVerifier.verify(approval, ok, false);
            assertThat(recovered.status()).isEqualTo("RECOVERED");
        } finally {
            threadPoolTarget.applyCircuitBreaker("CLOSED");
        }
    }

    @Test
    void symptomOnlyRetrievalEndpointMeasuresNoHintDegradation() throws Exception {
        mockMvc.perform(post("/api/eval/retrieval?topK=8&symptomOnly=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCases").value(30))
                .andExpect(jsonPath("$.distinctToolCount").value(52))
                .andExpect(jsonPath("$.strategies.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(7)));
    }

    private OpsTool slowTool(String name, long sleepMs, CountDownLatch entered, CountDownLatch proceed) {
        ToolDescriptor desc = new ToolDescriptor(name, "remediation", "slow test tool",
                ToolRiskLevel.HIGH_RISK_WRITE, Map.of("k", "string"), List.of("test"));
        return new OpsTool() {
            @Override
            public ToolDescriptor descriptor() {
                return desc;
            }

            @Override
            public ToolExecutionResult execute(String callId, Map<String, Object> arguments) {
                if (entered != null) {
                    entered.countDown();
                }
                try {
                    if (proceed != null) {
                        proceed.await(5, TimeUnit.SECONDS);
                    }
                    if (sleepMs > 0) {
                        Thread.sleep(sleepMs);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return ToolExecutionResult.ok(callId, name, "completed", Map.of("ok", true), sleepMs);
            }
        };
    }
}
