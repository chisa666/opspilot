package com.opspilot.core.engine;

import com.opspilot.common.model.AgentEventType;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.IncidentMemory;
import com.opspilot.common.model.IncidentScenario;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.RunSummary;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.context.ContextCompressor;
import com.opspilot.core.guardrail.AgentGuardrailProperties;
import com.opspilot.core.guardrail.ApprovalDecisionRequest;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.core.guardrail.DurableWriteToolExecutor;
import com.opspilot.core.guardrail.IdempotencyAndLockService;
import com.opspilot.core.guardrail.ToolArgumentValidator;
import com.opspilot.core.llm.DynamicByokLlmClient;
import com.opspilot.core.llm.LlmClient;
import com.opspilot.core.llm.LlmOverride;
import com.opspilot.core.llm.LlmResponse;
import com.opspilot.core.llm.LlmRoutingConfig;
import com.opspilot.core.memory.LayeredMemoryService;
import com.opspilot.core.observability.AgentTraceService;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.core.routing.HybridToolRouter;
import com.opspilot.core.routing.ToolRouteResult;
import com.opspilot.core.stream.SseEventHub;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;
import com.opspilot.mcp.tool.OpsTool;
import com.opspilot.mcp.tool.OpsToolRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Durable Agent orchestration loop running on JDK 21 Virtual Threads.
 * Integrates Hybrid Tool RAG routing, PostgreSQL/H2 checkpoints, HITL pause/resume,
 * crash/restart DB rehydration, Redis distributed lock + idempotency, LLM retries,
 * loop detection, consecutive failure circuit breaker, and Token budget limits.
 */
@Service
public class AgentOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(AgentOrchestrator.class);
    private static final int DEFAULT_TOP_K_TOOLS = 8;
    private static final Duration WRITE_LOCK_TTL = Duration.ofSeconds(30);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final LlmClient llmClient;
    private final DynamicByokLlmClient byokLlmClient;
    private final OpsToolRegistry toolRegistry;
    private final SimulatedIncidentStore incidentStore;
    private final HybridToolRouter toolRouter;
    private final ToolArgumentValidator argumentValidator;
    private final IdempotencyAndLockService lockService;
    private final DurableWriteToolExecutor durableWriteToolExecutor;
    private final PostRemediationVerifier postRemediationVerifier;
    private final ApprovalService approvalService;
    private final ObjectProvider<OutboxTaskWorker> outboxWorkerProvider;
    private final RunStateRepository runStateRepository;
    private final AgentGuardrailProperties guardrailProperties;
    private final LayeredMemoryService memoryService;
    private final ContextCompressor contextCompressor;
    private final AgentTraceService traceService;
    private final SseEventHub eventHub;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, GraphState> runs = new ConcurrentHashMap<>();
    private final Map<String, List<ToolDescriptor>> runRoutedTools = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> runSeenCalls = new ConcurrentHashMap<>();
    // Transient per-run BYOK routing credentials & options (never persisted to DB/checkpoints/logs)
    private final Map<String, LlmRoutingConfig> runLlmRoutings = new ConcurrentHashMap<>();
    private final Map<String, RunOptions> runOptionsMap = new ConcurrentHashMap<>();

    public record RunOptions(
            int topK,
            boolean disableMemoryRecall,
            boolean disableMemoryWrite,
            boolean dryRunWrites,
            LlmRoutingConfig llmRouting
    ) {
        public RunOptions(int topK, boolean disableMemoryRecall, boolean disableMemoryWrite, LlmRoutingConfig llmRouting) {
            this(topK, disableMemoryRecall, disableMemoryWrite, false, llmRouting);
        }

        public static RunOptions defaults(LlmRoutingConfig routing) {
            return new RunOptions(DEFAULT_TOP_K_TOOLS, false, false, false, routing);
        }

        public static RunOptions evalIsolated(int topK, LlmRoutingConfig routing) {
            return new RunOptions(topK, true, true, true, routing);
        }
    }

    public AgentOrchestrator(
            LlmClient llmClient,
            DynamicByokLlmClient byokLlmClient,
            OpsToolRegistry toolRegistry,
            SimulatedIncidentStore incidentStore,
            HybridToolRouter toolRouter,
            ToolArgumentValidator argumentValidator,
            IdempotencyAndLockService lockService,
            DurableWriteToolExecutor durableWriteToolExecutor,
            PostRemediationVerifier postRemediationVerifier,
            ApprovalService approvalService,
            ObjectProvider<OutboxTaskWorker> outboxWorkerProvider,
            RunStateRepository runStateRepository,
            AgentGuardrailProperties guardrailProperties,
            LayeredMemoryService memoryService,
            ContextCompressor contextCompressor,
            AgentTraceService traceService,
            SseEventHub eventHub
    ) {
        this.llmClient = llmClient;
        this.byokLlmClient = byokLlmClient;
        this.toolRegistry = toolRegistry;
        this.incidentStore = incidentStore;
        this.toolRouter = toolRouter;
        this.argumentValidator = argumentValidator;
        this.lockService = lockService;
        this.durableWriteToolExecutor = durableWriteToolExecutor;
        this.postRemediationVerifier = postRemediationVerifier;
        this.approvalService = approvalService;
        this.outboxWorkerProvider = outboxWorkerProvider;
        this.runStateRepository = runStateRepository;
        this.guardrailProperties = guardrailProperties;
        this.memoryService = memoryService;
        this.contextCompressor = contextCompressor;
        this.traceService = traceService;
        this.eventHub = eventHub;
    }

    public GraphState startRun(String incidentId, String customAlertMessage) {
        return startRun(incidentId, customAlertMessage, (LlmRoutingConfig) null);
    }

    public GraphState startRun(String incidentId, String customAlertMessage, LlmOverride llmOverride) {
        return startRun(incidentId, customAlertMessage,
                llmOverride != null && llmOverride.isValid() ? LlmRoutingConfig.single(llmOverride) : null);
    }

    public GraphState startRun(String incidentId, String customAlertMessage, LlmRoutingConfig routingConfig) {
        return startRun(incidentId, customAlertMessage, RunOptions.defaults(routingConfig));
    }

    public GraphState startRun(String incidentId, String customAlertMessage, RunOptions options) {
        RunOptions safeOpts = options == null ? RunOptions.defaults(null) : options;
        String runId = "run-" + UUID.randomUUID().toString().substring(0, 8);
        Optional<IncidentScenario> scenarioOpt = incidentStore.findById(incidentId);

        String serviceName = scenarioOpt.map(IncidentScenario::serviceName).orElse(null);
        String alertMessage = (customAlertMessage != null && !customAlertMessage.isBlank())
                ? customAlertMessage
                : scenarioOpt.map(IncidentScenario::alertMessage).orElse("收到未指定详情的微服务异常告警");

        GraphState state = new GraphState(runId, incidentId, serviceName, alertMessage);
        state.addMessage("user", alertMessage);
        state.setRunConfig(Map.of(
                "topK", safeOpts.topK(),
                "disableMemoryRecall", safeOpts.disableMemoryRecall(),
                "disableMemoryWrite", safeOpts.disableMemoryWrite(),
                "dryRunWrites", safeOpts.dryRunWrites()
        ));
        runs.put(runId, state);
        runSeenCalls.put(runId, ConcurrentHashMap.newKeySet());
        runOptionsMap.put(runId, safeOpts);
        if (safeOpts.llmRouting() != null && safeOpts.llmRouting().isValid()) {
            runLlmRoutings.put(runId, safeOpts.llmRouting());
        }
        runStateRepository.upsertRun(state);

        virtualExecutor.submit(() -> executeInitial(state));
        return state;
    }

    private void executeInitial(GraphState state) {
        String runId = state.getRunId();
        try {
            state.setStatus(RunStatus.RUNNING);
            traceService.startTrace(runId);
            approvalService.saveCheckpoint(state, "init");

            LlmRoutingConfig routing = runLlmRoutings.get(runId);
            String activeLlmMode = routing != null ? routing.formatModeLabel(llmClient.mode()) : llmClient.mode();
            eventHub.publish(runId, AgentEventType.RUN_STARTED, "init", Map.of(
                    "incidentId", state.getIncidentId() == null ? "" : state.getIncidentId(),
                    "serviceName", state.getServiceName() == null ? "" : state.getServiceName(),
                    "alertMessage", state.getAlertMessage(),
                    "llmMode", activeLlmMode,
                    "lockBackend", lockService.backendMode(),
                    "persistenceBackend", runStateRepository.backendMode(),
                    "streamBackend", eventHub.backendMode(),
                    "virtualThread", Thread.currentThread().isVirtual()
            ));

            RunOptions opts = runOptionsMap.getOrDefault(runId, RunOptions.defaults(routing));
            int requestedTopK = Math.max(1, opts.topK());

            long routeStart = System.currentTimeMillis();
            ToolRouteResult routeResult = toolRouter.route(state.getAlertMessage(), requestedTopK);
            long routeMs = System.currentTimeMillis() - routeStart;
            traceService.recordSpan(runId, "TOOL_ROUTER", "hybrid_tool_rag", "OK", routeMs, 0, 0,
                    Map.of("totalTools", routeResult.totalToolCount(),
                            "selectedTools", routeResult.selectedToolCount(),
                            "tokenSavedPct", routeResult.tokenSavedPct()), null);
            runRoutedTools.put(runId, routeResult.selectedTools());
            state.setSelectedTools(routeResult.selectedTools().stream().map(ToolDescriptor::name).toList());

            Map<String, Object> routingMetrics = new LinkedHashMap<>();
            routingMetrics.put("totalToolCount", routeResult.totalToolCount());
            routingMetrics.put("selectedToolCount", routeResult.selectedToolCount());
            routingMetrics.put("fullCatalogEstimatedTokens", routeResult.fullCatalogEstimatedTokens());
            routingMetrics.put("routedEstimatedTokens", routeResult.routedEstimatedTokens());
            routingMetrics.put("tokenSavedPct", routeResult.tokenSavedPct());
            state.setRoutingMetrics(routingMetrics);
            approvalService.saveCheckpoint(state, "tool_router");

            Map<String, Object> routedPayload = new LinkedHashMap<>(routingMetrics);
            routedPayload.put("tools", state.getSelectedTools());
            routedPayload.put("rankings", routeResult.rankings());
            eventHub.publish(runId, AgentEventType.TOOL_ROUTED, "tool_router", routedPayload);

            // Layered long-term memory recall (skipped when eval isolation is enabled)
            if (opts.disableMemoryRecall()) {
                state.setRecalledMemories(List.of());
            } else {
                eventHub.publish(runId, AgentEventType.NODE_ENTERED, "memory_recall", Map.of(
                        "backend", memoryService.backendMode(),
                        "service", state.getServiceName() == null ? "" : state.getServiceName()
                ));
                long memStart = System.currentTimeMillis();
                List<IncidentMemory> memories = memoryService.recall(state.getServiceName(), state.getAlertMessage(), 3);
                long memMs = System.currentTimeMillis() - memStart;
                traceService.recordSpan(runId, "MEMORY_RECALL", memoryService.backendMode(), "OK", memMs, 0, 0,
                        Map.of("recalledCount", memories.size()), null);
                state.setRecalledMemories(memories);
                if (!memories.isEmpty()) {
                    String recallSummary = memories.stream()
                            .map(m -> m.title() + " (sim=" + m.similarityScore() + ")")
                            .reduce((a, b) -> a + "；" + b).orElse("");
                    eventHub.publish(runId, AgentEventType.THOUGHT, "memory_recall", Map.of(
                            "thought", "从长期故障记忆库（" + memoryService.backendMode() + "）召回 "
                                    + memories.size() + " 条相似历史复盘：" + recallSummary,
                            "recalledCount", memories.size(),
                            "memoryIds", memories.stream().map(IncidentMemory::memoryId).toList()
                    ));
                }
            }
            approvalService.saveCheckpoint(state, "memory_recall");

            continueLoop(state);
        } catch (Exception ex) {
            failRun(state, ex);
        }
    }

    /**
     * Atomically resolves a pending HITL approval AND enqueues a durable Outbox task in ONE DB transaction.
     * Even if the JVM crashes immediately after commit, OutboxTaskWorker recovers and executes it on restart.
     */
    public ApprovalRequest resolveApproval(String approvalId, ApprovalDecisionRequest decision) {
        String reviewer = (decision.reviewer() == null || decision.reviewer().isBlank())
                ? "oncall-engineer" : decision.reviewer();
        String comment = decision.comment() == null ? "" : decision.comment();

        ApprovalService.ApprovalDecisionOutcome outcome =
                approvalService.decideAndEnqueueOutbox(approvalId, decision.approved(), reviewer, comment);
        ApprovalRequest updated = outcome.approval();

        rehydrateRunState(updated.runId()).ifPresent(state -> state.addApprovalHistory(updated));
        eventHub.publish(updated.runId(), AgentEventType.APPROVAL_RESOLVED, "hitl_gate", Map.of(
                "approvalId", updated.approvalId(),
                "toolName", updated.toolName(),
                "status", updated.status(),
                "reviewer", reviewer,
                "comment", comment,
                "idempotencyKey", updated.idempotencyKey(),
                "outboxTaskId", outcome.outboxTask().taskId()
        ));

        outboxWorkerProvider.ifAvailable(OutboxTaskWorker::triggerImmediateDrain);
        return updated;
    }

    /**
     * Executed exclusively by OutboxTaskWorker after acquiring a durable DB lease.
     */
    public void executeApprovedOutboxTask(OutboxTask task) {
        ApprovalRequest approval = approvalService.findById(task.approvalId())
                .orElseThrow(() -> new IllegalStateException("Approval not found for outbox task: " + task.approvalId()));
        GraphState state = rehydrateRunState(task.runId())
                .orElseThrow(() -> new IllegalStateException("Run state not found for outbox task: " + task.taskId()));
        if (state.getStatus() == RunStatus.COMPLETED || state.getStatus() == RunStatus.CANCELLED) {
            return;
        }
        Map<String, Object> payload = task.payload() == null ? Map.of() : task.payload();
        boolean approved = Boolean.TRUE.equals(payload.get("approved")) || "APPROVED".equalsIgnoreCase(approval.status());
        String reviewer = String.valueOf(payload.getOrDefault("reviewer", "oncall-engineer"));
        String comment = String.valueOf(payload.getOrDefault("comment", ""));
        resumeAfterApproval(state, approval, approved, reviewer, comment);
    }

    /**
     * Resumes an interrupted run from its latest monotonically versioned DB checkpoint.
     * Safely delegates to OutboxTaskWorker if a decided approval exists instead of re-entering the planner blindly.
     */
    public GraphState resumeFromCheckpoint(String runId) {
        GraphState state = rehydrateRunState(runId)
                .orElseThrow(() -> new java.util.NoSuchElementException("Run not found: " + runId));
        if (state.getStatus() == RunStatus.COMPLETED || state.getStatus() == RunStatus.CANCELLED) {
            return state;
        }
        // Check whether a decided approval still needs outbox execution
        List<ApprovalRequest> approvals = approvalService.listByRun(runId);
        boolean hasDecidedApproval = approvals.stream()
                .anyMatch(a -> "APPROVED".equalsIgnoreCase(a.status()) || "REJECTED".equalsIgnoreCase(a.status()));
        if (state.getStatus() == RunStatus.WAITING_APPROVAL) {
            if (hasDecidedApproval) {
                outboxWorkerProvider.ifAvailable(OutboxTaskWorker::triggerImmediateDrain);
            }
            return state;
        }
        state.setStatus(RunStatus.RUNNING);
        runStateRepository.upsertRun(state);
        virtualExecutor.submit(() -> {
            try {
                continueLoop(state);
            } catch (Exception ex) {
                failRun(state, ex);
            }
        });
        return state;
    }

    private void resumeAfterApproval(
            GraphState state,
            ApprovalRequest approval,
            boolean approved,
            String reviewer,
            String comment
    ) {
        String runId = state.getRunId();
        try {
            state.setPendingApproval(null);
            state.setStatus(RunStatus.RUNNING);
            String callId = "call-hitl-" + state.getStepCount();

            ToolExecutionResult result;
            if (!approved) {
                String msg = "人工审批拒绝（" + reviewer + "）" + (comment.isBlank() ? "" : ": " + comment);
                result = ToolExecutionResult.fail(callId, approval.toolName(), msg, 0);
                state.setRecoveryStatus(PostRemediationVerifier.STATUS_NOT_APPLICABLE);
            } else {
                result = executeProtectedWrite(callId, approval);
            }

            state.addObservation(result);
            approvalService.saveCheckpoint(state, "tool_executor:" + approval.toolName());
            eventHub.publish(runId, AgentEventType.TOOL_RESULT, "tool_executor", Map.of(
                    "callId", result.callId(),
                    "toolName", result.toolName(),
                    "success", result.success(),
                    "summary", result.summary(),
                    "latencyMs", result.latencyMs(),
                    "data", result.data(),
                    "idempotencyKey", approval.idempotencyKey(),
                    "lockBackend", lockService.backendMode()
            ));

            if (approved) {
                boolean dryRun = resolveDryRunWrites(state);
                PostRemediationVerifier.VerificationOutcome outcome =
                        postRemediationVerifier.verify(approval, result, dryRun);
                state.setRecoveryStatus(outcome.status());
                state.setRecoveryEvidence(outcome.evidence());

                boolean verifyOk = PostRemediationVerifier.STATUS_RECOVERED.equals(outcome.status())
                        || PostRemediationVerifier.STATUS_MITIGATED.equals(outcome.status())
                        || PostRemediationVerifier.STATUS_SIMULATED.equals(outcome.status());
                ToolExecutionResult verifyObs = new ToolExecutionResult(
                        "call-verify-" + state.getStepCount(),
                        "verify_recovery",
                        verifyOk,
                        outcome.summary(),
                        outcome.evidence(),
                        outcome.latencyMs(),
                        verifyOk ? null : outcome.summary()
                );
                state.addObservation(verifyObs);
                approvalService.saveCheckpoint(state, "recovery_verifier");
                traceService.recordSpan(runId, "VERIFIER", "verify_recovery:" + approval.toolName(),
                        outcome.status(), outcome.latencyMs(), 0, 0, outcome.evidence(),
                        verifyOk ? null : outcome.summary());
                eventHub.publish(runId, AgentEventType.TOOL_RESULT, "recovery_verifier", Map.of(
                        "callId", verifyObs.callId(),
                        "toolName", verifyObs.toolName(),
                        "success", verifyObs.success(),
                        "recoveryStatus", outcome.status(),
                        "summary", verifyObs.summary(),
                        "latencyMs", verifyObs.latencyMs(),
                        "data", verifyObs.data()
                ));
            }

            continueLoop(state);
        } catch (Exception ex) {
            failRun(state, ex);
        }
    }

    private ToolExecutionResult executeProtectedWrite(String callId, ApprovalRequest approval) {
        GraphState state = rehydrateRunState(approval.runId()).orElse(null);
        boolean dryRun = resolveDryRunWrites(state);
        return durableWriteToolExecutor.executeProtectedWrite(callId, approval, dryRun);
    }

    /**
     * Authoritative isolation resolver: trusts persisted GraphState.runConfig over volatile memory maps.
     * Fails closed (dryRun=true) if runConfig is missing on recovery to prevent accidental real writes.
     */
    boolean resolveDryRunWrites(GraphState state) {
        if (state != null && state.getRunConfig() != null && state.getRunConfig().containsKey("dryRunWrites")) {
            return Boolean.TRUE.equals(state.getRunConfig().get("dryRunWrites"));
        }
        if (state != null) {
            RunOptions opts = runOptionsMap.get(state.getRunId());
            if (opts != null) {
                return opts.dryRunWrites();
            }
        }
        log.warn("Missing persisted runConfig.dryRunWrites for runId={}; failing closed (dryRun=true)",
                state == null ? "null" : state.getRunId());
        return true;
    }

    private void continueLoop(GraphState state) {
        String runId = state.getRunId();
        List<ToolDescriptor> routedTools = runRoutedTools.computeIfAbsent(runId, k -> rebuildRoutedTools(state));
        Set<String> seenCalls = runSeenCalls.computeIfAbsent(runId, k -> ConcurrentHashMap.newKeySet());
        int consecutiveFailures = 0;

        while (state.getStepCount() < guardrailProperties.getMaxSteps()) {
            int step = state.incrementStep();
            eventHub.publish(runId, AgentEventType.NODE_ENTERED, "planner", Map.of("step", step));

            long llmStart = System.currentTimeMillis();
            LlmResponse response = callLlmWithRetry(state, routedTools);
            long llmMs = System.currentTimeMillis() - llmStart;
            state.addTokens(response.promptTokens(), response.completionTokens());
            traceService.recordSpan(runId, "LLM", "plan_step_" + step, "OK", llmMs,
                    response.promptTokens(), response.completionTokens(),
                    Map.of("step", step, "finalAnswer", response.finalAnswer()), null);
            eventHub.publish(runId, AgentEventType.THOUGHT, "planner", Map.of(
                    "step", step,
                    "thought", response.thought(),
                    "totalTokens", state.getTotalTokens()
            ));

            if (state.getTotalTokens() > guardrailProperties.getMaxTotalTokens()) {
                throw new IllegalStateException("超出单次任务 Token 预算上限 ("
                        + guardrailProperties.getMaxTotalTokens() + ")，已触发成本熔断（当前: "
                        + state.getTotalTokens() + "）");
            }

            if (response.finalAnswer()) {
                state.setFinalReport(response.content());
                state.setStatus(RunStatus.COMPLETED);
                RunOptions doneOpts = clearTransientRunMaps(runId);
                approvalService.saveCheckpoint(state, "end");
                traceService.updateTraceTotals(state);
                if (doneOpts == null || !doneOpts.disableMemoryWrite()) {
                    try {
                        String title = (state.getServiceName() == null ? "service" : state.getServiceName())
                                + " " + (state.getIncidentId() == null ? state.getRunId() : state.getIncidentId()) + " 排障复盘";
                        String condensed = contextCompressor.compressToolOutput("postmortem", response.content(), 600).compressedText();
                        memoryService.recordWithConflictResolution(
                                state.getServiceName(), "POSTMORTEM", title, condensed,
                                Map.of("runId", runId, "incidentId", state.getIncidentId() == null ? "" : state.getIncidentId())
                        );
                    } catch (Exception memEx) {
                        log.warn("Failed to archive postmortem memory for runId={}: {}", runId, memEx.getMessage());
                    }
                }
                eventHub.publish(runId, AgentEventType.FINAL_ANSWER, "synthesizer", Map.of(
                        "report", response.content(),
                        "stepCount", state.getStepCount(),
                        "totalTokens", state.getTotalTokens()
                ));
                eventHub.publish(runId, AgentEventType.RUN_COMPLETED, "end", Map.of(
                        "status", RunStatus.COMPLETED.name(),
                        "stepCount", state.getStepCount(),
                        "totalTokens", state.getTotalTokens()
                ));
                return;
            }

            String callSignature = response.toolName() + ":" + response.toolArgs();
            if (!seenCalls.add(callSignature)) {
                throw new IllegalStateException("检测到重复工具调用死循环，已触发熔断：" + response.toolName());
            }

            Optional<OpsTool> toolOpt = toolRegistry.findByName(response.toolName());
            if (toolOpt.isEmpty()) {
                consecutiveFailures++;
                String callId = "call-" + step;
                ToolExecutionResult missing = ToolExecutionResult.fail(callId, response.toolName(),
                        "未知工具：" + response.toolName(), 0);
                state.addObservation(missing);
                approvalService.saveCheckpoint(state, "tool_executor:" + response.toolName());
                eventHub.publish(runId, AgentEventType.TOOL_RESULT, "tool_executor", Map.of(
                        "callId", missing.callId(), "toolName", missing.toolName(),
                        "success", false, "summary", missing.summary(), "latencyMs", 0, "data", Map.of()
                ));
                checkFailureBreaker(consecutiveFailures);
                continue;
            }

            OpsTool tool = toolOpt.get();
            ToolArgumentValidator.ValidationResult validation =
                    argumentValidator.validate(tool.descriptor(), response.toolArgs());
            if (!validation.ok()) {
                consecutiveFailures++;
                String callId = "call-" + step;
                ToolExecutionResult invalid = ToolExecutionResult.fail(callId, response.toolName(),
                        validation.errorMessage(), 0);
                state.addObservation(invalid);
                approvalService.saveCheckpoint(state, "guardrail:" + response.toolName());
                eventHub.publish(runId, AgentEventType.TOOL_RESULT, "guardrail", Map.of(
                        "callId", invalid.callId(), "toolName", invalid.toolName(),
                        "success", false, "summary", invalid.summary(), "latencyMs", 0, "data", Map.of()
                ));
                checkFailureBreaker(consecutiveFailures);
                continue;
            }

            String callId = "call-" + step;
            eventHub.publish(runId, AgentEventType.TOOL_CALLED, "tool_executor", Map.of(
                    "callId", callId,
                    "toolName", response.toolName(),
                    "riskLevel", tool.descriptor().riskLevel().name(),
                    "arguments", response.toolArgs()
            ));

            if (tool.descriptor().riskLevel() == ToolRiskLevel.HIGH_RISK_WRITE) {
                CheckpointRecord checkpoint = approvalService.saveCheckpoint(state, "hitl_gate:" + tool.descriptor().name());
                ApprovalRequest approval = approvalService.createApproval(
                        state,
                        checkpoint,
                        tool.descriptor().name(),
                        response.toolArgs(),
                        tool.descriptor().riskLevel(),
                        response.thought()
                );
                // Set pendingApproval BEFORE transitioning status to WAITING_APPROVAL
                // so polling observers never observe WAITING_APPROVAL with a null approval.
                state.setPendingApproval(approval);
                state.setStatus(RunStatus.WAITING_APPROVAL);
                approvalService.saveCheckpoint(state, "hitl_gate:" + tool.descriptor().name());
                traceService.recordSpan(runId, "GUARDRAIL", "hitl_pause:" + tool.descriptor().name(), "WAITING",
                        0L, 0, 0, Map.of("approvalId", approval.approvalId(), "riskLevel", approval.riskLevel().name()), null);
                traceService.updateTraceTotals(state);

                eventHub.publish(runId, AgentEventType.APPROVAL_REQUIRED, "hitl_gate", Map.of(
                        "approvalId", approval.approvalId(),
                        "checkpointId", checkpoint.checkpointId(),
                        "toolName", approval.toolName(),
                        "riskLevel", approval.riskLevel().name(),
                        "arguments", approval.arguments(),
                        "reason", approval.reason(),
                        "idempotencyKey", approval.idempotencyKey()
                ));
                return;
            }

            ToolExecutionResult rawResult = tool.execute(callId, response.toolArgs());
            ToolExecutionResult result = compressIfVerbose(rawResult);
            traceService.recordSpan(runId, "TOOL", result.toolName(), result.success() ? "OK" : "FAIL",
                    result.latencyMs(), 0, 0, Map.of("callId", result.callId()), result.errorMessage());
            consecutiveFailures = result.success() ? 0 : consecutiveFailures + 1;
            state.addObservation(result);
            approvalService.saveCheckpoint(state, "tool_executor:" + tool.descriptor().name());
            eventHub.publish(runId, AgentEventType.TOOL_RESULT, "tool_executor", Map.of(
                    "callId", result.callId(),
                    "toolName", result.toolName(),
                    "success", result.success(),
                    "summary", result.summary(),
                    "latencyMs", result.latencyMs(),
                    "data", result.data()
            ));
            checkFailureBreaker(consecutiveFailures);
        }

        throw new IllegalStateException("超出最大推理步数限制 (" + guardrailProperties.getMaxSteps() + ")，已触发预算熔断");
    }

    private LlmResponse callLlmWithRetry(GraphState state, List<ToolDescriptor> routedTools) {
        int maxRetries = Math.max(0, guardrailProperties.getMaxLlmRetries());
        LlmRoutingConfig routing = runLlmRoutings.get(state.getRunId());
        RuntimeException last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                if (routing != null && routing.isValid()) {
                    DynamicByokLlmClient.FailoverCallResult result =
                            byokLlmClient.planNextWithFailover(state, routedTools, routing);
                    if (result.attemptedCount() > 1) {
                        eventHub.publish(state.getRunId(), AgentEventType.THOUGHT, "llm_failover", Map.of(
                                "thought", "主节点不可用，已自动切换至备用节点 "
                                        + result.usedProvider() + " / " + result.usedModel()
                                        + "（已尝试 " + result.attemptedCount() + " 个节点）",
                                "usedProvider", result.usedProvider(),
                                "usedModel", result.usedModel(),
                                "attemptedCount", result.attemptedCount(),
                                "failedProviders", result.failedProviders()
                        ));
                    }
                    return result.response();
                }
                return llmClient.planNext(state, routedTools);
            } catch (RuntimeException ex) {
                last = ex;
                log.warn("LLM call attempt {}/{} failed for runId={}: {}",
                        attempt + 1, maxRetries + 1, state.getRunId(), ex.getMessage());
                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(150L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ex;
                    }
                }
            }
        }
        throw last;
    }

    private void checkFailureBreaker(int consecutiveFailures) {
        if (consecutiveFailures >= guardrailProperties.getMaxConsecutiveToolFailures()) {
            throw new IllegalStateException("工具连续失败达到上限 ("
                    + guardrailProperties.getMaxConsecutiveToolFailures() + ")，已触发熔断");
        }
    }

    private Optional<GraphState> rehydrateRunState(String runId) {
        GraphState cached = runs.get(runId);
        if (cached != null) {
            restoreOptionsFromRunConfig(cached);
            return Optional.of(cached);
        }
        Optional<GraphState> fromDb = runStateRepository.findRunById(runId);
        fromDb.ifPresent(state -> {
            runs.put(runId, state);
            runRoutedTools.put(runId, rebuildRoutedTools(state));
            Set<String> seen = ConcurrentHashMap.newKeySet();
            for (ToolExecutionResult obs : state.getToolObservations()) {
                seen.add(obs.toolName() + ":rehydrated-" + obs.callId());
            }
            runSeenCalls.put(runId, seen);
            restoreOptionsFromRunConfig(state);
            log.info("Rehydrated GraphState from DB checkpoint for runId={}, status={}, step={}",
                    runId, state.getStatus(), state.getStepCount());
        });
        return fromDb;
    }

    private void restoreOptionsFromRunConfig(GraphState state) {
        String runId = state.getRunId();
        if (!runOptionsMap.containsKey(runId) && state.getRunConfig() != null && !state.getRunConfig().isEmpty()) {
            Map<String, Object> cfg = state.getRunConfig();
            int topK = cfg.get("topK") instanceof Number num ? num.intValue() : DEFAULT_TOP_K_TOOLS;
            boolean disableRecall = Boolean.TRUE.equals(cfg.get("disableMemoryRecall"));
            boolean disableWrite = Boolean.TRUE.equals(cfg.get("disableMemoryWrite"));
            // Fail closed if dryRunWrites key is missing in runConfig
            boolean dryRunWrites = !cfg.containsKey("dryRunWrites") || Boolean.TRUE.equals(cfg.get("dryRunWrites"));
            runOptionsMap.put(runId, new RunOptions(topK, disableRecall, disableWrite, dryRunWrites, null));
        }
    }

    private List<ToolDescriptor> rebuildRoutedTools(GraphState state) {
        if (state.getSelectedTools() == null || state.getSelectedTools().isEmpty()) {
            return List.copyOf(toolRegistry.listDescriptors());
        }
        List<ToolDescriptor> restored = new ArrayList<>();
        for (String name : state.getSelectedTools()) {
            toolRegistry.findByName(name).ifPresent(t -> restored.add(t.descriptor()));
        }
        return restored.isEmpty() ? List.copyOf(toolRegistry.listDescriptors()) : restored;
    }

    private ToolExecutionResult compressIfVerbose(ToolExecutionResult result) {
        String rawDataStr = String.valueOf(result.data());
        if (rawDataStr.length() <= ContextCompressor.DEFAULT_MAX_CHARS) {
            return result;
        }
        ContextCompressor.CompressionResult compressed =
                contextCompressor.compressToolOutput(result.toolName(), rawDataStr, ContextCompressor.DEFAULT_MAX_CHARS);
        Map<String, Object> compactData = new LinkedHashMap<>();
        compactData.put("compressed", true);
        compactData.put("originalChars", compressed.originalChars());
        compactData.put("compressedChars", compressed.compressedChars());
        compactData.put("savedPct", compressed.savedPct());
        compactData.put("content", compressed.compressedText());
        return new ToolExecutionResult(
                result.callId(), result.toolName(), result.success(),
                result.summary() + " [已压缩节省 " + compressed.savedPct() + "%]",
                compactData, result.latencyMs(), result.errorMessage()
        );
    }

    private void failRun(GraphState state, Exception ex) {
        log.error("Agent run failed: runId={}", state.getRunId(), ex);
        clearTransientRunMaps(state.getRunId());
        state.setStatus(RunStatus.FAILED);
        state.setErrorMessage(ex.getMessage());
        try {
            approvalService.saveCheckpoint(state, "error");
            traceService.recordSpan(state.getRunId(), "GUARDRAIL", "run_error", "ERROR",
                    0L, 0, 0, Map.of(), ex.getMessage());
            traceService.updateTraceTotals(state);
        } catch (Exception persistEx) {
            log.warn("Failed to persist error checkpoint for runId={}", state.getRunId(), persistEx);
        }
        eventHub.publish(state.getRunId(), AgentEventType.ERROR, "error", Map.of(
                "message", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()
        ));
    }

    public Optional<GraphState> getRun(String runId) {
        return rehydrateRunState(runId);
    }

    public List<RunSummary> listRecentRuns(int limit) {
        return runStateRepository.listRecentRuns(limit);
    }

    public List<CheckpointRecord> getCheckpoints(String runId) {
        return runStateRepository.findCheckpointsByRunId(runId);
    }

    private RunOptions clearTransientRunMaps(String runId) {
        runRoutedTools.remove(runId);
        runSeenCalls.remove(runId);
        runLlmRoutings.remove(runId);
        return runOptionsMap.remove(runId);
    }

    /**
     * Periodically evicts finished runs from in-memory cache so long-running deployments stay bounded.
     * Evicted runs transparently rehydrate from DB checkpoints on demand.
     */
    @Scheduled(fixedDelay = 60000)
    public void evictCompletedRuns() {
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(10));
        int evicted = 0;
        for (Map.Entry<String, GraphState> entry : new ArrayList<>(runs.entrySet())) {
            GraphState st = entry.getValue();
            boolean finished = st.getStatus() == RunStatus.COMPLETED
                    || st.getStatus() == RunStatus.FAILED
                    || st.getStatus() == RunStatus.CANCELLED;
            if (finished && st.getUpdatedAt() != null && st.getUpdatedAt().isBefore(cutoff)) {
                evictInMemoryCache(entry.getKey());
                evicted++;
            }
        }
        if (runs.size() > 200) {
            List<Map.Entry<String, GraphState>> candidates = runs.entrySet().stream()
                    .filter(e -> e.getValue().getStatus() == RunStatus.COMPLETED
                            || e.getValue().getStatus() == RunStatus.FAILED
                            || e.getValue().getStatus() == RunStatus.CANCELLED)
                    .sorted(Comparator.comparing(e -> e.getValue().getUpdatedAt() == null
                            ? Instant.EPOCH : e.getValue().getUpdatedAt()))
                    .toList();
            int toDrop = Math.min(candidates.size(), runs.size() - 200);
            for (int i = 0; i < toDrop; i++) {
                evictInMemoryCache(candidates.get(i).getKey());
                evicted++;
            }
        }
        if (evicted > 0) {
            log.info("Evicted {} completed runs from in-memory cache (remaining={})", evicted, runs.size());
        }
    }

    public int cachedRunCount() {
        return runs.size();
    }

    /**
     * Evicts in-memory state for a run to simulate a JVM crash/restart during testing.
     */
    public void evictInMemoryCache(String runId) {
        runs.remove(runId);
        runRoutedTools.remove(runId);
        runSeenCalls.remove(runId);
        runLlmRoutings.remove(runId);
        runOptionsMap.remove(runId);
    }

    @PreDestroy
    public void shutdown() {
        virtualExecutor.close();
    }
}
