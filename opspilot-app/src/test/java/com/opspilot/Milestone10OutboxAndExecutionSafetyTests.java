package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.engine.OutboxTaskWorker;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.core.guardrail.DurableWriteToolExecutor;
import com.opspilot.core.persistence.RunStateRepository;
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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone10OutboxAndExecutionSafetyTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private ApprovalService approvalService;

    @Autowired
    private OutboxTaskWorker outboxTaskWorker;

    @Autowired
    private DurableWriteToolExecutor durableWriteToolExecutor;

    @Autowired
    private RunStateRepository repository;

    @Test
    void crashImmediatelyAfterApprovalCommitRecoversViaOutbox5OutOf5() throws Exception {
        for (int iter = 1; iter <= 5; iter++) {
            String incidentId = (iter % 2 == 1) ? "INC-001" : "INC-002";
            String runId = startRunAndWaitForApproval(incidentId);
            JsonNode paused = fetchRunJson(runId);
            String approvalId = paused.get("pendingApproval").get("approvalId").asText();

            // Simulate exact audit crash window: commit CAS approval + outbox task atomically,
            // then wipe ALL in-memory state BEFORE any worker thread runs.
            ApprovalService.ApprovalDecisionOutcome outcome =
                    approvalService.decideAndEnqueueOutbox(approvalId, true, "crash-test", "iter-" + iter);
            assertThat(outcome.approval().status()).isEqualTo("APPROVED");
            assertThat(outcome.outboxTask().status()).isEqualTo("PENDING");

            orchestrator.evictInMemoryCache(runId);

            // Simulate server restart draining pending outbox tasks
            outboxTaskWorker.reconcileAndProcessOnce();

            JsonNode done = waitForStatus(runId, "COMPLETED");
            assertThat(done.get("status").asText())
                    .as("iteration %d runId=%s must recover to COMPLETED", iter, runId)
                    .isEqualTo("COMPLETED");

            OutboxTask finishedTask = repository.findOutboxTaskByApprovalId(approvalId).orElseThrow();
            assertThat(finishedTask.status()).isEqualTo("COMPLETED");

            List<ToolExecutionRecord> execs = repository.findToolExecutionsByRunId(runId);
            assertThat(execs).hasSize(1);
            assertThat(execs.get(0).status()).isEqualTo(ToolExecutionStatus.SUCCESS);

            // Verify checkpoint versions strictly increase monotonically
            List<CheckpointRecord> cps = repository.findCheckpointsByRunId(runId);
            assertThat(cps.size()).isGreaterThanOrEqualTo(6);
            for (int i = 1; i < cps.size(); i++) {
                assertThat(cps.get(i).version()).isGreaterThan(cps.get(i - 1).version());
            }
        }
    }

    @Test
    void multiWorkerConcurrentClaimAllowsExactlyOneWinnerAndExpiredLeaseCanBeReclaimed() throws Exception {
        String runId = startRunAndWaitForApproval("INC-003");
        GraphState state = repository.findRunById(runId).orElseThrow();
        String approvalId = state.getPendingApproval().approvalId();
        String taskId = "obx-race-" + UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();

        repository.insertOutboxTask(new OutboxTask(
                taskId, "NOOP_TEST", runId, approvalId, Map.of(),
                "PENDING", null, null, 0, 3, null, now, now
        ));

        int workers = 8;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger(0);
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            for (int i = 0; i < workers; i++) {
                String wid = "worker-" + i;
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        if (outboxTaskWorker.tryClaimTask(taskId, wid, Instant.now().plusSeconds(30))) {
                            winners.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                    }
                });
            }
            ready.await();
            go.countDown();
        }
        assertThat(winners.get()).isEqualTo(1);

        // Insert another task whose lease is already expired -> new worker MUST be able to reclaim it
        String runId2 = startRunAndWaitForApproval("INC-004");
        String approvalId2 = repository.findRunById(runId2).orElseThrow().getPendingApproval().approvalId();
        String expiredTaskId = "obx-exp-" + UUID.randomUUID().toString().substring(0, 8);
        repository.insertOutboxTask(new OutboxTask(
                expiredTaskId, "NOOP_TEST", runId2, approvalId2, Map.of(),
                "CLAIMED", "dead-worker", Instant.now().minusSeconds(10), 0, 3, null, now, now
        ));
        boolean reclaimed = outboxTaskWorker.tryClaimTask(expiredTaskId, "rescue-worker", Instant.now().plusSeconds(30));
        assertThat(reclaimed).isTrue();
    }

    @Test
    void unknownExecutionStatusBlocksBlindRetryUntilReconciled() throws Exception {
        String runId = "run-unk-" + UUID.randomUUID().toString().substring(0, 8);
        GraphState state = new GraphState(runId, "INC-001", "order-service", "UNKNOWN test");
        repository.upsertRun(state);

        String idempKey = runId + ":rollback_release:deadbeef0001";
        String actionId = DurableWriteToolExecutor.buildBusinessActionId(
                "rollback_release", Map.of("service", "unknown-svc-" + runId, "version", "v9.9.9")
        );
        Instant now = Instant.now();
        repository.insertToolExecution(new ToolExecutionRecord(
                "exec-unk-" + UUID.randomUUID().toString().substring(0, 6),
                runId,
                "apr-unk",
                actionId,
                idempKey,
                "rollback_release",
                Map.of("service", "unknown-svc-" + runId, "version", "v9.9.9"),
                ToolExecutionStatus.UNKNOWN,
                1,
                null,
                "socket timeout after send",
                "等待对账",
                now,
                null,
                now
        ));

        ApprovalRequest approval = new ApprovalRequest(
                "apr-unk", runId, "cp-none", "rollback_release",
                Map.of("service", "unknown-svc-" + runId, "version", "v9.9.9"),
                ToolRiskLevel.HIGH_RISK_WRITE, "retry test", idempKey, "APPROVED", now
        );

        ToolExecutionResult result = durableWriteToolExecutor.executeProtectedWrite("call-unk-1", approval);
        assertThat(result.success()).isFalse();
        assertThat(result.summary()).contains("UNKNOWN");
    }

    @Test
    void crossRunBusinessActionIdDeduplicatesDuplicateWriteAcrossDifferentRuns() {
        String uniqueVersion = "v-dedup-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> args = Map.of("service", "dedup-svc", "version", uniqueVersion);
        Instant now = Instant.now();

        String runA = "run-a-" + UUID.randomUUID().toString().substring(0, 6);
        String runB = "run-b-" + UUID.randomUUID().toString().substring(0, 6);
        repository.upsertRun(new GraphState(runA, "INC-001", "dedup-svc", "Alert A"));
        repository.upsertRun(new GraphState(runB, "INC-001", "dedup-svc", "Alert B"));

        ApprovalRequest approvalA = new ApprovalRequest(
                "apr-a-" + UUID.randomUUID().toString().substring(0, 6),
                runA, "cp-a", "rollback_release", args, ToolRiskLevel.HIGH_RISK_WRITE,
                "first alert", ApprovalService.buildIdempotencyKey(runA, "rollback_release", args), "APPROVED", now
        );
        ApprovalRequest approvalB = new ApprovalRequest(
                "apr-b-" + UUID.randomUUID().toString().substring(0, 6),
                runB, "cp-b", "rollback_release", args, ToolRiskLevel.HIGH_RISK_WRITE,
                "duplicate alert", ApprovalService.buildIdempotencyKey(runB, "rollback_release", args), "APPROVED", now
        );

        ToolExecutionResult resA = durableWriteToolExecutor.executeProtectedWrite("call-a", approvalA);
        assertThat(resA.success()).isTrue();
        assertThat(resA.data()).doesNotContainKey("deduplicated");

        ToolExecutionResult resB = durableWriteToolExecutor.executeProtectedWrite("call-b", approvalB);
        assertThat(resB.success()).isTrue();
        assertThat(resB.data()).containsEntry("deduplicated", true);
        assertThat(resB.data()).containsEntry("originalRunId", runA);
        assertThat(resB.summary()).contains("跨 Run 幂等命中");
    }

    @Test
    void rejectedApprovalCompletesOutboxWithoutExecutingWriteTool() throws Exception {
        String runId = startRunAndWaitForApproval("INC-005");
        String approvalId = fetchRunJson(runId).get("pendingApproval").get("approvalId").asText();

        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":false,"reviewer":"oncall-sec","comment":"denied"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        JsonNode done = waitForStatus(runId, "COMPLETED");
        assertThat(done.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(repository.findToolExecutionsByRunId(runId)).isEmpty();
        assertThat(repository.findOutboxTaskByApprovalId(approvalId).orElseThrow().status()).isEqualTo("COMPLETED");

        mockMvc.perform(get("/api/outbox/tasks?limit=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].taskId").exists());
    }

    private String startRunAndWaitForApproval(String incidentId) throws Exception {
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidentId":"%s"}
                                """.formatted(incidentId)))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = objectMapper.readTree(start.getResponse().getContentAsString()).get("runId").asText();
        JsonNode paused = waitForStatus(runId, "WAITING_APPROVAL");
        assertThat(paused.get("status").asText()).isEqualTo("WAITING_APPROVAL");
        return runId;
    }

    private JsonNode fetchRunJson(String runId) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/runs/" + runId))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode waitForStatus(String runId, String expected) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode state = null;
        while (Instant.now().isBefore(deadline)) {
            state = fetchRunJson(runId);
            String st = state.get("status").asText();
            if (expected.equals(st) || "FAILED".equals(st)) {
                return state;
            }
            Thread.sleep(50);
        }
        return state;
    }
}
