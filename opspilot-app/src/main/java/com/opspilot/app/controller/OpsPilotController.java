package com.opspilot.app.controller;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentTrace;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.IncidentMemory;
import com.opspilot.common.model.IncidentScenario;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunSummary;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.engine.OutboxTaskWorker;
import com.opspilot.core.guardrail.ApprovalDecisionRequest;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.core.guardrail.IdempotencyAndLockService;
import com.opspilot.core.guardrail.ToolExecutionReconciler;
import com.opspilot.core.live.AlertmanagerWebhookPayload;
import com.opspilot.core.live.ChaosLabService;
import com.opspilot.core.live.OpsTargetProperties;
import com.opspilot.core.live.ThreadPoolChaosTargetService;
import com.opspilot.core.llm.DynamicByokLlmClient;
import com.opspilot.core.llm.LlmClient;
import com.opspilot.core.llm.LlmOverride;
import com.opspilot.core.llm.LlmRoutingConfig;
import com.opspilot.core.memory.LayeredMemoryService;
import com.opspilot.core.memory.MemoryUpsertResult;
import com.opspilot.core.observability.AgentTraceService;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.core.routing.HybridToolRouter;
import com.opspilot.core.routing.ToolRouteResult;
import com.opspilot.core.stream.SseEventHub;
import com.opspilot.eval.DefaultEvalRunner;
import com.opspilot.eval.benchmark.EvalComparisonReport;
import com.opspilot.eval.benchmark.LlmAbEvalReport;
import com.opspilot.eval.benchmark.ReliabilityEvalReport;
import com.opspilot.eval.benchmark.RetrievalAblationReport;
import com.opspilot.eval.replay.RecordedTrajectory;
import com.opspilot.eval.replay.ReplayReport;
import com.opspilot.eval.replay.RunTrajectoryRecorder;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;
import com.opspilot.mcp.server.McpOpsToolBridge;
import com.opspilot.mcp.tool.OpsTool;
import com.opspilot.mcp.tool.OpsToolRegistry;
import com.opspilot.sandbox.SandboxExecutor;
import com.opspilot.sandbox.SandboxRequest;
import com.opspilot.sandbox.SandboxResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class OpsPilotController {

    private final AgentOrchestrator orchestrator;
    private final OutboxTaskWorker outboxTaskWorker;
    private final SimulatedIncidentStore incidentStore;
    private final OpsToolRegistry toolRegistry;
    private final HybridToolRouter toolRouter;
    private final ApprovalService approvalService;
    private final IdempotencyAndLockService lockService;
    private final ToolExecutionReconciler toolExecutionReconciler;
    private final RunStateRepository runStateRepository;
    private final LayeredMemoryService memoryService;
    private final AgentTraceService traceService;
    private final RunTrajectoryRecorder trajectoryRecorder;
    private final DefaultEvalRunner evalRunner;
    private final SseEventHub eventHub;
    private final LlmClient llmClient;
    private final DynamicByokLlmClient byokLlmClient;
    private final SandboxExecutor sandboxExecutor;
    private final ChaosLabService chaosLabService;
    private final ThreadPoolChaosTargetService threadPoolTarget;
    private final OpsTargetProperties targetProperties;
    private final String telemetryMode;
    private final boolean publicDemo;

    public OpsPilotController(
            AgentOrchestrator orchestrator,
            OutboxTaskWorker outboxTaskWorker,
            SimulatedIncidentStore incidentStore,
            OpsToolRegistry toolRegistry,
            HybridToolRouter toolRouter,
            ApprovalService approvalService,
            IdempotencyAndLockService lockService,
            ToolExecutionReconciler toolExecutionReconciler,
            RunStateRepository runStateRepository,
            LayeredMemoryService memoryService,
            AgentTraceService traceService,
            RunTrajectoryRecorder trajectoryRecorder,
            DefaultEvalRunner evalRunner,
            SseEventHub eventHub,
            LlmClient llmClient,
            DynamicByokLlmClient byokLlmClient,
            SandboxExecutor sandboxExecutor,
            ChaosLabService chaosLabService,
            ThreadPoolChaosTargetService threadPoolTarget,
            OpsTargetProperties targetProperties,
            @Value("${opspilot.telemetry.mode:simulated}") String telemetryMode,
            @Value("${opspilot.public-demo:false}") boolean publicDemo
    ) {
        this.orchestrator = orchestrator;
        this.outboxTaskWorker = outboxTaskWorker;
        this.incidentStore = incidentStore;
        this.toolRegistry = toolRegistry;
        this.toolRouter = toolRouter;
        this.approvalService = approvalService;
        this.lockService = lockService;
        this.toolExecutionReconciler = toolExecutionReconciler;
        this.runStateRepository = runStateRepository;
        this.memoryService = memoryService;
        this.traceService = traceService;
        this.trajectoryRecorder = trajectoryRecorder;
        this.evalRunner = evalRunner;
        this.eventHub = eventHub;
        this.llmClient = llmClient;
        this.byokLlmClient = byokLlmClient;
        this.sandboxExecutor = sandboxExecutor;
        this.chaosLabService = chaosLabService;
        this.threadPoolTarget = threadPoolTarget;
        this.targetProperties = targetProperties;
        this.telemetryMode = telemetryMode;
        this.publicDemo = publicDemo;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.ofEntries(
                Map.entry("status", "UP"),
                Map.entry("app", "OpsPilot"),
                Map.entry("llmMode", llmClient.mode()),
                Map.entry("embeddingProvider", toolRouter.embeddingProviderName()),
                Map.entry("telemetryMode", telemetryMode),
                Map.entry("publicDemo", publicDemo),
                Map.entry("sandboxMode", sandboxExecutor.mode()),
                Map.entry("lockBackend", lockService.backendMode()),
                Map.entry("persistenceBackend", runStateRepository.backendMode()),
                Map.entry("memoryBackend", memoryService.backendMode()),
                Map.entry("streamBackend", eventHub.backendMode()),
                Map.entry("eventBroadcastMode", eventHub.broadcastMode()),
                Map.entry("sseActiveConnections", eventHub.activeSubscriberCount()),
                Map.entry("inMemoryRunCacheSize", orchestrator.cachedRunCount()),
                Map.entry("toolCount", toolRegistry.size()),
                Map.entry("mcpEnabled", true),
                Map.entry("mcpEndpoint", "/mcp"),
                Map.entry("mcpProtocol", "STATELESS"),
                Map.entry("mcpToolCount", McpOpsToolBridge.EXPOSED_MCP_TOOLS.size()),
                Map.entry("scenarioCount", incidentStore.findAll().size()),
                Map.entry("javaVersion", System.getProperty("java.version")),
                Map.entry("virtualThreadsEnabled", true)
        );
    }

    @GetMapping("/scenarios")
    public Collection<IncidentScenario> listScenarios() {
        return incidentStore.findAll();
    }

    @GetMapping("/tools")
    public Collection<ToolDescriptor> listTools() {
        return toolRegistry.listDescriptors();
    }

    @GetMapping("/mcp/status")
    public Map<String, Object> mcpStatus() {
        return Map.of(
                "enabled", true,
                "protocol", "STATELESS",
                "endpoint", "/mcp",
                "serverName", "opspilot-mcp-server",
                "exposedToolCount", McpOpsToolBridge.EXPOSED_MCP_TOOLS.size(),
                "exposedTools", McpOpsToolBridge.EXPOSED_MCP_TOOLS,
                "clientConfig", Map.of(
                        "mcpServers", Map.of(
                                "opspilot", Map.of("url", "http://localhost:8080/mcp")
                        )
                )
        );
    }

    @PostMapping("/tools/{toolName}/test")
    public ResponseEntity<ToolExecutionResult> testReadOnlyTool(
            @PathVariable String toolName,
            @RequestBody(required = false) Map<String, Object> arguments
    ) {
        Optional<OpsTool> toolOpt = toolRegistry.findByName(toolName);
        if (toolOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ToolExecutionResult.fail("try-notfound", toolName, "未找到工具：" + toolName, 0));
        }
        OpsTool tool = toolOpt.get();
        if (tool.descriptor().riskLevel() != ToolRiskLevel.READ_ONLY) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ToolExecutionResult.fail("try-blocked", toolName,
                            "安全护栏：试运行台仅允许执行只读工具，写操作必须通过排障流程人工审批（HITL）", 0));
        }
        String callId = "try-" + UUID.randomUUID().toString().substring(0, 8);
        ToolExecutionResult result = tool.execute(callId, arguments == null ? Map.of() : arguments);
        return ResponseEntity.ok(result);
    }

    @GetMapping("/tools/route")
    public ToolRouteResult routeTools(
            @RequestParam("query") String query,
            @RequestParam(value = "topK", defaultValue = "8") int topK
    ) {
        return toolRouter.route(query, topK);
    }

    @GetMapping("/runs")
    public List<RunSummary> listRecentRuns(@RequestParam(value = "limit", defaultValue = "20") int limit) {
        return orchestrator.listRecentRuns(limit);
    }

    @PostMapping("/runs")
    public ResponseEntity<Map<String, Object>> startRun(
            @RequestBody(required = false) StartRunRequest request,
            @RequestHeader(value = "X-LLM-Base-Url", required = false) String byokBaseUrl,
            @RequestHeader(value = "X-LLM-Api-Key", required = false) String byokApiKey,
            @RequestHeader(value = "X-LLM-Model", required = false) String byokModel
    ) {
        String incidentId = request == null ? "INC-001" : request.incidentId();
        String alertMessage = request == null ? null : request.alertMessage();
        LlmRoutingConfig routing = null;
        if (request != null && request.llmRouting() != null && request.llmRouting().isValid()) {
            routing = request.llmRouting();
        } else {
            LlmOverride legacy = buildOverride(byokBaseUrl, byokApiKey, byokModel);
            if (legacy != null) {
                routing = LlmRoutingConfig.single(legacy);
            }
        }
        GraphState state = orchestrator.startRun(incidentId, alertMessage, routing);
        String activeMode = routing != null ? routing.formatModeLabel(llmClient.mode()) : llmClient.mode();
        return ResponseEntity.accepted().body(Map.of(
                "runId", state.getRunId(),
                "incidentId", state.getIncidentId() == null ? "" : state.getIncidentId(),
                "status", state.getStatus().name(),
                "llmMode", activeMode
        ));
    }

    @PostMapping("/llm/test-connection")
    public ResponseEntity<Map<String, Object>> testByokConnection(@RequestBody(required = false) ByokTestRequest request) {
        LlmOverride override = request == null ? null
                : new LlmOverride(request.providerName(), request.baseUrl(), request.apiKey(), request.model());
        Map<String, Object> result = byokLlmClient.testConnection(override);
        return ResponseEntity.ok(result);
    }

    @PostMapping("/llm/models")
    public ResponseEntity<Map<String, Object>> fetchModels(@RequestBody(required = false) ModelsFetchRequest request) {
        if (request == null) {
            return ResponseEntity.ok(Map.of("ok", false, "models", List.of(), "count", 0, "latencyMs", 0,
                    "message", "请提供站点 Base URL"));
        }
        return ResponseEntity.ok(byokLlmClient.fetchModels(request.baseUrl(), request.apiKey()));
    }

    private LlmOverride buildOverride(String baseUrl, String apiKey, String model) {
        if (baseUrl == null || baseUrl.isBlank() || model == null || model.isBlank()) {
            return null;
        }
        return LlmOverride.of(baseUrl.trim(), apiKey == null ? "" : apiKey.trim(), model.trim());
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<GraphState> getRun(@PathVariable String runId) {
        return orchestrator.getRun(runId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/runs/{runId}/checkpoints")
    public List<CheckpointRecord> getRunCheckpoints(@PathVariable String runId) {
        return orchestrator.getCheckpoints(runId);
    }

    @GetMapping("/runs/{runId}/executions")
    public List<ToolExecutionRecord> getRunExecutions(@PathVariable String runId) {
        return runStateRepository.findToolExecutionsByRunId(runId);
    }

    @GetMapping("/outbox/tasks")
    public List<OutboxTask> listOutboxTasks(@RequestParam(value = "limit", defaultValue = "30") int limit) {
        return runStateRepository.listRecentOutboxTasks(limit);
    }

    @PostMapping("/outbox/reconcile")
    public Map<String, Object> reconcileOutbox() {
        int processed = outboxTaskWorker.reconcileAndProcessOnce();
        return Map.of("workerId", outboxTaskWorker.workerId(), "processed", processed);
    }

    @GetMapping("/executions/unknown")
    public List<ToolExecutionRecord> listUnknownExecutions(
            @RequestParam(value = "limit", defaultValue = "50") int limit
    ) {
        return runStateRepository.findToolExecutionsByStatus(ToolExecutionStatus.UNKNOWN, limit);
    }

    @PostMapping("/executions/{executionId}/reconcile")
    public ResponseEntity<?> reconcileExecution(
            @PathVariable String executionId,
            @RequestBody(required = false) ReconcileExecutionRequest request
    ) {
        Optional<ToolExecutionRecord> opt = runStateRepository.findToolExecutionById(executionId);
        if (opt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Execution record not found: " + executionId));
        }
        ToolExecutionRecord record = opt.get();
        if (record.status() != ToolExecutionStatus.UNKNOWN) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Only UNKNOWN executions can be reconciled, current=" + record.status()));
        }
        String action = (request == null || request.action() == null || request.action().isBlank())
                ? "AUTO" : request.action().trim().toUpperCase();
        String note = (request == null || request.note() == null) ? "" : request.note().trim();

        return switch (action) {
            case "AUTO" -> {
                ToolExecutionReconciler.ReconciliationOutcome outcome = toolExecutionReconciler.reconcileUnknown(record);
                if (outcome.resolved() && outcome.reconciledResult() != null) {
                    runStateRepository.transitionToolExecutionStatus(
                            executionId, ToolExecutionStatus.UNKNOWN, ToolExecutionStatus.SUCCESS,
                            outcome.reconciledResult(), null, outcome.note(), false
                    );
                    lockService.storeIdempotentResult(record.idempotencyKey(), outcome.reconciledResult(),
                            java.time.Duration.ofHours(24));
                    yield ResponseEntity.ok(Map.of("executionId", executionId, "status", "SUCCESS",
                            "resolved", true, "note", outcome.note()));
                }
                yield ResponseEntity.ok(Map.of("executionId", executionId, "status", "UNKNOWN",
                        "resolved", false, "note", outcome.note()));
            }
            case "MARK_SUCCESS" -> {
                String finalNote = note.isEmpty() ? "人工对账确认外部操作已生效" : note;
                ToolExecutionResult manualOk = ToolExecutionResult.ok(
                        executionId, record.toolName(), finalNote,
                        Map.of("manualReconcile", true, "action", "MARK_SUCCESS"), 0L
                );
                runStateRepository.transitionToolExecutionStatus(
                        executionId, ToolExecutionStatus.UNKNOWN, ToolExecutionStatus.SUCCESS,
                        manualOk, null, finalNote, false
                );
                lockService.storeIdempotentResult(record.idempotencyKey(), manualOk, java.time.Duration.ofHours(24));
                yield ResponseEntity.ok(Map.of("executionId", executionId, "status", "SUCCESS",
                        "resolved", true, "note", finalNote));
            }
            case "MARK_FAILED" -> {
                String finalNote = note.isEmpty() ? "人工对账确认外部操作未生效，标记失败" : note;
                runStateRepository.transitionToolExecutionStatus(
                        executionId, ToolExecutionStatus.UNKNOWN, ToolExecutionStatus.FAILED,
                        null, finalNote, finalNote, false
                );
                yield ResponseEntity.ok(Map.of("executionId", executionId, "status", "FAILED",
                        "resolved", true, "note", finalNote));
            }
            default -> ResponseEntity.badRequest()
                    .body(Map.of("error", "不支持的 action，仅支持 AUTO / MARK_SUCCESS / MARK_FAILED"));
        };
    }

    public record ReconcileExecutionRequest(String action, String note) {
    }

    @PostMapping("/runs/{runId}/resume")
    public ResponseEntity<?> resumeRun(@PathVariable String runId) {
        try {
            GraphState state = orchestrator.resumeFromCheckpoint(runId);
            return ResponseEntity.ok(Map.of(
                    "runId", state.getRunId(),
                    "status", state.getStatus().name(),
                    "stepCount", state.getStepCount()
            ));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
        }
    }

    @GetMapping("/runs/{runId}/events")
    public List<AgentEvent> getRunEvents(
            @PathVariable String runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId
    ) {
        if (lastEventId != null && !lastEventId.isBlank()) {
            return eventHub.readAfter(runId, lastEventId);
        }
        return eventHub.getHistory(runId);
    }

    @GetMapping(value = "/runs/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRun(
            @PathVariable String runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId
    ) {
        return eventHub.subscribe(runId, lastEventId);
    }

    @GetMapping("/approvals")
    public List<ApprovalRequest> listApprovals() {
        return approvalService.listAll();
    }

    @GetMapping("/runs/{runId}/approvals")
    public List<ApprovalRequest> listRunApprovals(@PathVariable String runId) {
        return approvalService.listByRun(runId);
    }

    @PostMapping("/approvals/{approvalId}/decision")
    public ResponseEntity<?> decideApproval(
            @PathVariable String approvalId,
            @RequestBody ApprovalDecisionRequest decision
    ) {
        try {
            ApprovalRequest updated = orchestrator.resolveApproval(approvalId, decision);
            return ResponseEntity.ok(updated);
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage()));
        }
    }

    @GetMapping("/memories")
    public List<IncidentMemory> listMemories(
            @RequestParam(value = "service", required = false, defaultValue = "") String service,
            @RequestParam(value = "activeOnly", defaultValue = "true") boolean activeOnly
    ) {
        return memoryService.listByService(service, activeOnly);
    }

    @GetMapping("/memories/search")
    public List<IncidentMemory> searchMemories(
            @RequestParam(value = "service", required = false, defaultValue = "") String service,
            @RequestParam("query") String query,
            @RequestParam(value = "topK", defaultValue = "3") int topK
    ) {
        return memoryService.recall(service, query, topK);
    }

    @PostMapping("/memories")
    public MemoryUpsertResult createMemory(@RequestBody CreateMemoryRequest request) {
        return memoryService.recordWithConflictResolution(
                request.serviceName(),
                request.memoryType(),
                request.title(),
                request.content(),
                request.metadata() == null ? Map.of() : request.metadata()
        );
    }

    @PostMapping("/sandbox/execute")
    public SandboxResult executeSandbox(@RequestBody SandboxExecuteRequest request) {
        String runId = (request.runId() == null || request.runId().isBlank()) ? "manual" : request.runId();
        String lang = (request.language() == null || request.language().isBlank()) ? "sh" : request.language();
        return sandboxExecutor.execute(new SandboxRequest(runId, lang, request.script(), request.timeoutSeconds(), Map.of()));
    }

    @GetMapping("/sandbox/stats")
    public Map<String, Object> sandboxStats() {
        return sandboxExecutor.stats();
    }

    @GetMapping("/runs/{runId}/trace")
    public ResponseEntity<AgentTrace> getRunTrace(@PathVariable String runId) {
        return traceService.findTraceByRunId(runId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/traces")
    public List<AgentTrace> listTraces(@RequestParam(value = "limit", defaultValue = "20") int limit) {
        return traceService.listRecentTraces(limit);
    }

    @GetMapping("/runs/{runId}/record")
    public ResponseEntity<?> recordRun(@PathVariable String runId) {
        try {
            return ResponseEntity.ok(trajectoryRecorder.recordFromRun(runId));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/runs/{runId}/replay")
    public ResponseEntity<?> replayRun(@PathVariable String runId) {
        try {
            RecordedTrajectory trajectory = trajectoryRecorder.recordFromRun(runId);
            ReplayReport report = trajectoryRecorder.replayOffline(trajectory);
            return ResponseEntity.ok(report);
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/eval/benchmark")
    public EvalComparisonReport runEvalBenchmark() {
        return evalRunner.runComparativeBenchmark();
    }

    @PostMapping("/eval/retrieval")
    public RetrievalAblationReport runRetrievalAblation(
            @RequestParam(value = "topK", defaultValue = "8") int topK,
            @RequestParam(value = "symptomOnly", defaultValue = "false") boolean symptomOnly
    ) {
        return evalRunner.runRetrievalAblation(topK, symptomOnly);
    }

    @PostMapping("/eval/reliability")
    public ReliabilityEvalReport runReliabilitySuite() {
        return evalRunner.runReliabilitySuite();
    }

    @PostMapping("/eval/llm-ab")
    public LlmAbEvalReport runLlmAbEval(@RequestBody(required = false) LlmAbRequest request) {
        int maxCases = (request == null || request.maxCases() <= 0) ? 5 : request.maxCases();
        List<Integer> topKs = (request == null || request.topKs() == null || request.topKs().isEmpty())
                ? List.of(52, 8) : request.topKs();
        LlmRoutingConfig routing = request == null ? null : request.llmRouting();
        return evalRunner.runRealLlmAbEval(routing, maxCases, topKs);
    }

    public record LlmAbRequest(int maxCases, List<Integer> topKs, LlmRoutingConfig llmRouting) {
    }

    @GetMapping("/eval/runs")
    public List<Map<String, Object>> listEvalRuns(@RequestParam(value = "limit", defaultValue = "20") int limit) {
        return evalRunner.listRecentEvals(limit);
    }

    @GetMapping("/targets")
    public Map<String, Object> listTargets() {
        return Map.of(
                "telemetryMode", telemetryMode,
                "llmMode", llmClient.mode(),
                "persistenceBackend", runStateRepository.backendMode(),
                "memoryBackend", memoryService.backendMode(),
                "streamBackend", eventHub.backendMode(),
                "gitRepoPath", targetProperties.getGitRepoPath(),
                "monitoredContainers", targetProperties.getMonitoredContainers(),
                "services", targetProperties.getServiceCatalog()
        );
    }

    @PostMapping("/alerts/webhook")
    public ResponseEntity<Map<String, Object>> alertmanagerWebhook(@RequestBody AlertmanagerWebhookPayload payload) {
        String alertName = "ExternalAlert";
        String severity = "warning";
        String service = "postgres";
        String summary = "收到外部 Alertmanager 告警";

        if (payload != null && payload.alerts() != null && !payload.alerts().isEmpty()) {
            AlertmanagerWebhookPayload.AlertItem first = payload.alerts().get(0);
            if (first.labels() != null) {
                alertName = first.labels().getOrDefault("alertname", alertName);
                severity = first.labels().getOrDefault("severity", severity);
                service = first.labels().getOrDefault("service",
                        first.labels().getOrDefault("instance", service));
            }
            if (first.annotations() != null) {
                summary = first.annotations().getOrDefault("description",
                        first.annotations().getOrDefault("summary", summary));
            }
        }
        String formatted = "[Alertmanager:" + severity + "] " + alertName + " (service=" + service + "): " + summary;
        GraphState state = orchestrator.startRun(null, formatted);
        return ResponseEntity.accepted().body(Map.of(
                "runId", state.getRunId(),
                "alertName", alertName,
                "service", service,
                "severity", severity,
                "status", state.getStatus().name()
        ));
    }

    @PostMapping("/chaos/pg-slow-query")
    public ResponseEntity<Map<String, Object>> injectPgSlowQuery(@RequestBody(required = false) Map<String, Object> body) {
        if (publicDemo) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("injected", false, "reason", "公网演示模式已禁用故障注入"));
        }
        int seconds = 45;
        if (body != null && body.get("durationSeconds") != null) {
            try {
                seconds = Integer.parseInt(String.valueOf(body.get("durationSeconds")));
            } catch (NumberFormatException ignored) {
            }
        }
        return ResponseEntity.ok(chaosLabService.injectPgSlowQuery(seconds));
    }

    @PostMapping("/chaos/redis-big-keys")
    public ResponseEntity<Map<String, Object>> injectRedisBigKeys(@RequestBody(required = false) Map<String, Object> body) {
        if (publicDemo) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("injected", false, "reason", "公网演示模式已禁用故障注入"));
        }
        int count = 5;
        int sizeKb = 32;
        if (body != null) {
            if (body.get("count") != null) {
                try { count = Integer.parseInt(String.valueOf(body.get("count"))); } catch (NumberFormatException ignored) {}
            }
            if (body.get("sizeKb") != null) {
                try { sizeKb = Integer.parseInt(String.valueOf(body.get("sizeKb"))); } catch (NumberFormatException ignored) {}
            }
        }
        return ResponseEntity.ok(chaosLabService.injectRedisBigKeys(count, sizeKb));
    }

    @PostMapping("/chaos/thread-pool-exhaustion")
    public ResponseEntity<Map<String, Object>> injectThreadPoolExhaustion(@RequestBody(required = false) Map<String, Object> body) {
        if (publicDemo) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("injected", false, "reason", "公网演示模式已禁用故障注入"));
        }
        int taskCount = 28;
        int holdSeconds = 30;
        if (body != null) {
            if (body.get("taskCount") != null) {
                try { taskCount = Integer.parseInt(String.valueOf(body.get("taskCount"))); } catch (NumberFormatException ignored) {}
            }
            if (body.get("holdSeconds") != null) {
                try { holdSeconds = Integer.parseInt(String.valueOf(body.get("holdSeconds"))); } catch (NumberFormatException ignored) {}
            }
        }
        return ResponseEntity.ok(chaosLabService.injectThreadPoolExhaustion(taskCount, holdSeconds));
    }

    @GetMapping("/chaos/thread-pool/status")
    public Map<String, Object> threadPoolStatus() {
        return threadPoolTarget.snapshot();
    }

    @PostMapping("/chaos/verify-recovery")
    public Map<String, Object> verifyChaosRecovery(@RequestBody Map<String, Object> body) {
        String target = body == null ? "" : String.valueOf(body.getOrDefault("target", ""));
        return chaosLabService.verifyRecovery(target, body);
    }

    public record StartRunRequest(String incidentId, String alertMessage, LlmRoutingConfig llmRouting) {
    }

    public record ByokTestRequest(String providerName, String baseUrl, String apiKey, String model) {
    }

    public record ModelsFetchRequest(String baseUrl, String apiKey) {
    }

    public record CreateMemoryRequest(
            String serviceName,
            String memoryType,
            String title,
            String content,
            Map<String, Object> metadata
    ) {
    }

    public record SandboxExecuteRequest(String runId, String language, String script, long timeoutSeconds) {
    }
}
