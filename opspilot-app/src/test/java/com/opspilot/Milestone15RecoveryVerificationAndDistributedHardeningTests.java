package com.opspilot;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.engine.OutboxTaskWorker;
import com.opspilot.core.guardrail.ApprovalDecisionRequest;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.core.stream.EventStreamStore;
import com.opspilot.core.stream.InMemoryEventBroadcaster;
import com.opspilot.core.stream.SseEventHub;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone15RecoveryVerificationAndDistributedHardeningTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private ApprovalService approvalService;

    @Autowired
    private RunStateRepository runStateRepository;

    @Autowired
    private OutboxTaskWorker outboxTaskWorker;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void approvedRunAutomaticallyExecutesPostRemediationVerification() {
        String runId = orchestrator.startRun(
                "INC-001", null, AgentOrchestrator.RunOptions.evalIsolated(8, null)
        ).getRunId();
        GraphState paused = waitFor(runId, Set.of(RunStatus.WAITING_APPROVAL, RunStatus.COMPLETED, RunStatus.FAILED));
        assertThat(paused).isNotNull();
        assertThat(paused.getPendingApproval()).isNotNull();

        orchestrator.resolveApproval(
                paused.getPendingApproval().approvalId(),
                new ApprovalDecisionRequest(true, "m15-test", "approve with recovery check")
        );

        GraphState done = waitFor(runId, Set.of(RunStatus.COMPLETED, RunStatus.FAILED));
        assertThat(done).isNotNull();
        assertThat(done.getStatus()).isEqualTo(RunStatus.COMPLETED);
        assertThat(done.getRecoveryStatus()).isEqualTo("RECOVERED");
        assertThat(done.getToolObservations().stream().anyMatch(o -> "verify_recovery".equals(o.toolName()))).isTrue();
        assertThat(done.getFinalReport()).contains("RECOVERED");
    }

    @Test
    void concurrentCheckpointSavesProduceUniqueMonotonicVersions() throws Exception {
        String runId = "run-cp-" + UUID.randomUUID().toString().substring(0, 8);
        GraphState state = new GraphState(runId, "INC-001", "order-service", "concurrent cp test");
        runStateRepository.upsertRun(state);

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<CheckpointRecord>> futures = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return approvalService.saveCheckpoint(state, "concurrent");
                }));
            }
            start.countDown();
            for (Future<CheckpointRecord> f : futures) {
                assertThat(f.get()).isNotNull();
            }
        }

        List<CheckpointRecord> saved = runStateRepository.findCheckpointsByRunId(runId);
        assertThat(saved).hasSize(threads);
        List<Integer> versions = saved.stream().map(CheckpointRecord::version).sorted().toList();
        assertThat(versions).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }

    @Test
    void sseReplayBufferingPreventsLiveEventFromSkippingOlderHistory() throws Exception {
        InMemoryEventBroadcaster broadcaster = new InMemoryEventBroadcaster();
        AtomicReference<SseEventHub> hubRef = new AtomicReference<>();

        EventStreamStore store = new EventStreamStore() {
            @Override
            public AgentEvent append(String runId, AgentEventType type, String node, Map<String, Object> payload) {
                return null;
            }

            @Override
            public List<AgentEvent> readAll(String runId) {
                return List.of();
            }

            @Override
            public List<AgentEvent> readAfter(String runId, String lastEventId) {
                // Simulate live Pub/Sub event seq=5 arriving mid-replay before older seq=2,3,4 return
                AgentEvent live5 = new AgentEvent(runId + ":5", runId, 5, AgentEventType.THOUGHT, "live", Map.of("seq", 5), Instant.now());
                hubRef.get().deliverLocal(live5);
                return List.of(
                        new AgentEvent(runId + ":2", runId, 2, AgentEventType.THOUGHT, "replay", Map.of("seq", 2), Instant.now()),
                        new AgentEvent(runId + ":3", runId, 3, AgentEventType.THOUGHT, "replay", Map.of("seq", 3), Instant.now()),
                        new AgentEvent(runId + ":4", runId, 4, AgentEventType.THOUGHT, "replay", Map.of("seq", 4), Instant.now()),
                        live5 // Overlap duplicate should be deduplicated
                );
            }

            @Override
            public String backendMode() {
                return "test-memory";
            }
        };

        SseEventHub hub = new SseEventHub(store, broadcaster);
        hubRef.set(hub);

        // Reflectively verify exact ordered send sequence via a recording SseEmitter subclass
        List<Long> sentSeqs = new CopyOnWriteArrayList<>();
        // Subscribe returns a normal SseEmitter; use reflection to swap? Better: capture via readAfter -> send test on SseEmitter subclass not needed
        // Instead invoke hub.subscribe() and inspect internal lastSentSeq + no exceptions; for exact ordering, check custom hub via send hook:
        var emitter = hub.subscribe("run-sse-buf", "run-sse-buf:1");
        assertThat(emitter).isNotNull();

        // Direct white-box verification using a subclassed SseEmitter via reflection on subscribe internals
        java.lang.reflect.Field emittersField = SseEventHub.class.getDeclaredField("emitters");
        emittersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, List<?>> map = (Map<String, List<?>>) emittersField.get(hub);
        assertThat(map.get("run-sse-buf")).hasSize(1);
        Object entry = map.get("run-sse-buf").get(0);
        java.lang.reflect.Field replayingField = entry.getClass().getDeclaredField("replaying");
        replayingField.setAccessible(true);
        java.lang.reflect.Field lastSeqField = entry.getClass().getDeclaredField("lastSentSeq");
        lastSeqField.setAccessible(true);
        assertThat(replayingField.getBoolean(entry)).isFalse();
        assertThat(((java.util.concurrent.atomic.AtomicLong) lastSeqField.get(entry)).get()).isEqualTo(5L);

        // Confirm a real recording test of ordering by verifying buffer drains 2,3,4,5 strictly ascending
        var orderedEmitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                for (var part : builder.build()) {
                    if (part.getData() instanceof AgentEvent ev) {
                        sentSeqs.add(ev.sequence());
                    }
                }
            }
        };
        var entryCtor = entry.getClass().getDeclaredConstructor(
                org.springframework.web.servlet.mvc.method.annotation.SseEmitter.class,
                java.util.concurrent.atomic.AtomicLong.class
        );
        entryCtor.setAccessible(true);
        Object testEntry = entryCtor.newInstance(orderedEmitter, new java.util.concurrent.atomic.AtomicLong(1L));

        java.lang.reflect.Method deliverMethod = SseEventHub.class.getDeclaredMethod("deliverToEntry", entry.getClass(), AgentEvent.class);
        deliverMethod.setAccessible(true);
        java.lang.reflect.Method sendIfNewerMethod = SseEventHub.class.getDeclaredMethod("sendIfNewer", entry.getClass(), AgentEvent.class);
        sendIfNewerMethod.setAccessible(true);
        java.lang.reflect.Field bufferField = entry.getClass().getDeclaredField("pendingBuffer");
        bufferField.setAccessible(true);

        // Live seq=5 arrives while replaying=true -> buffered, NOT sent yet
        deliverMethod.invoke(hub, testEntry,
                new AgentEvent("run-sse-ord:5", "run-sse-ord", 5, AgentEventType.THOUGHT, "live", Map.of(), Instant.now()));
        assertThat(sentSeqs).isEmpty();
        assertThat(((java.util.concurrent.atomic.AtomicLong) lastSeqField.get(testEntry)).get()).isEqualTo(1L);

        // Replay sends 2, 3, 4 then drains buffer (5) strictly in order
        for (long seq : List.of(2L, 3L, 4L)) {
            sendIfNewerMethod.invoke(hub, testEntry,
                    new AgentEvent("run-sse-ord:" + seq, "run-sse-ord", seq, AgentEventType.THOUGHT, "replay", Map.of(), Instant.now()));
        }
        @SuppressWarnings("unchecked")
        List<AgentEvent> buf = (List<AgentEvent>) bufferField.get(testEntry);
        for (AgentEvent ev : buf) {
            sendIfNewerMethod.invoke(hub, testEntry, ev);
        }
        buf.clear();
        replayingField.setBoolean(testEntry, false);

        assertThat(sentSeqs).containsExactly(2L, 3L, 4L, 5L);
        assertThat(((java.util.concurrent.atomic.AtomicLong) lastSeqField.get(testEntry)).get()).isEqualTo(5L);
        assertThat(buf).isEmpty();
    }

    @Test
    void staleExecutingSweeperAndManualReconcileApiWorkEndToEnd() throws Exception {
        String runId = "run-swp-" + UUID.randomUUID().toString().substring(0, 8);
        String execId = "exec-swp-" + UUID.randomUUID().toString().substring(0, 8);
        GraphState state = new GraphState(runId, "INC-001", "order-service", "stale executing test");
        runStateRepository.upsertRun(state);

        Instant old = Instant.now().minusSeconds(600);
        runStateRepository.insertToolExecution(new ToolExecutionRecord(
                execId, runId, null, "kill_slow_query:test", "idemp-" + execId,
                "kill_slow_query", Map.of("queryThreadId", 999),
                ToolExecutionStatus.EXECUTING, 0, null, null, null, old, null, old
        ));
        // Backdate updated_at directly so sweeper detects it as stale
        jdbcTemplate.update("UPDATE tool_execution_records SET updated_at = ? WHERE execution_id = ?",
                Timestamp.from(old), execId);

        int swept = outboxTaskWorker.sweepStaleExecutingOnce();
        assertThat(swept).isGreaterThanOrEqualTo(1);

        mockMvc.perform(get("/api/executions/unknown"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.executionId == '" + execId + "')]").exists());

        mockMvc.perform(post("/api/executions/" + execId + "/reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"MARK_SUCCESS\",\"note\":\"verified manually\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.resolved").value(true));

        ToolExecutionRecord updated = runStateRepository.findToolExecutionById(execId).orElseThrow();
        assertThat(updated.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
    }

    @Test
    void outboxLeaseRenewalExtendsLeaseOnlyForActiveOwner() {
        String runId = "run-lease-" + UUID.randomUUID().toString().substring(0, 8);
        String taskId = "obx-lease-" + UUID.randomUUID().toString().substring(0, 8);
        String approvalId = "apr-lease-" + UUID.randomUUID().toString().substring(0, 8);
        GraphState state = new GraphState(runId, "INC-001", "order-service", "lease renewal test");
        runStateRepository.upsertRun(state);

        Instant now = Instant.now();
        runStateRepository.insertOutboxTask(new OutboxTask(
                taskId, ApprovalService.TASK_TYPE_APPROVAL_RESUME, runId, approvalId,
                Map.of("approved", true), "PENDING", null, null, 0, 3, null, now, now
        ));

        Instant lease1 = now.plusSeconds(30);
        assertThat(runStateRepository.tryClaimOutboxTask(taskId, "worker-A", lease1)).isTrue();
        Instant lease2 = now.plusSeconds(120);
        assertThat(runStateRepository.renewOutboxLease(taskId, "worker-B", lease2)).isFalse();
        assertThat(runStateRepository.renewOutboxLease(taskId, "worker-A", lease2)).isTrue();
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
