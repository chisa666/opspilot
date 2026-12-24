package com.opspilot.core.guardrail;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.core.persistence.RunStateRepository;
import com.opspilot.mcp.tool.OpsTool;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Executes high-risk write tools with defense-in-depth guarantees:
 * 1) Redis idempotency cache fast path
 * 2) Durable DB tool_execution_records fact table (PENDING -> EXECUTING -> SUCCESS/FAILED/UNKNOWN)
 * 3) UNKNOWN-state reconciliation before any retry (never blindly repeats uncertain side effects)
 * 4) Cross-run business action_id deduplication within a configurable window
 * 5) Redis distributed lock with virtual-thread watchdog renewal + atomic Lua release
 */
@Component
public class DurableWriteToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(DurableWriteToolExecutor.class);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final RunStateRepository repository;
    private final IdempotencyAndLockService lockService;
    private final OpsToolRegistry toolRegistry;
    private final ToolExecutionReconciler reconciler;
    private final long crossRunDedupWindowSeconds;
    private final Duration writeLockTtl;

    public DurableWriteToolExecutor(
            RunStateRepository repository,
            IdempotencyAndLockService lockService,
            OpsToolRegistry toolRegistry,
            ToolExecutionReconciler reconciler,
            long crossRunDedupWindowSeconds
    ) {
        this(repository, lockService, toolRegistry, reconciler, crossRunDedupWindowSeconds, 30L);
    }

    @Autowired
    public DurableWriteToolExecutor(
            RunStateRepository repository,
            IdempotencyAndLockService lockService,
            OpsToolRegistry toolRegistry,
            ToolExecutionReconciler reconciler,
            @Value("${opspilot.guardrail.cross-run-dedup-window-seconds:600}") long crossRunDedupWindowSeconds,
            @Value("${opspilot.guardrail.write-lock-ttl-seconds:30}") long writeLockTtlSeconds
    ) {
        this.repository = repository;
        this.lockService = lockService;
        this.toolRegistry = toolRegistry;
        this.reconciler = reconciler;
        this.crossRunDedupWindowSeconds = Math.max(0L, crossRunDedupWindowSeconds);
        this.writeLockTtl = Duration.ofSeconds(Math.max(1L, writeLockTtlSeconds));
    }

    public ToolExecutionResult executeProtectedWrite(String callId, ApprovalRequest approval) {
        return executeProtectedWrite(callId, approval, false);
    }

    public ToolExecutionResult executeProtectedWrite(String callId, ApprovalRequest approval, boolean dryRun) {
        String idempKey = approval.idempotencyKey();
        String baseActionId = buildBusinessActionId(approval.toolName(), approval.arguments());
        String actionId = dryRun ? "dryrun:" + baseActionId : baseActionId;

        // 1. Fast path: Redis idempotency cache hit
        Optional<ToolExecutionResult> cached = lockService.getCachedIdempotentResult(idempKey);
        if (cached.isPresent()) {
            log.info("Idempotency cache hit for key={}", idempKey);
            return cached.get();
        }

        // 2. Durable DB fact check by per-run idempotencyKey
        Optional<ToolExecutionResult> dbChecked = checkExistingByIdempotencyKey(callId, idempKey);
        if (dbChecked.isPresent()) {
            return dbChecked.get();
        }

        // 3. Cross-run business action_id deduplication (skipped in dry-run eval isolation)
        if (!dryRun && crossRunDedupWindowSeconds > 0) {
            Optional<ToolExecutionRecord> crossRunHit = repository.findRecentSuccessfulByActionId(
                    actionId, Instant.now().minusSeconds(crossRunDedupWindowSeconds)
            );
            if (crossRunHit.isPresent()) {
                return buildCrossRunDedupResult(callId, approval, crossRunHit.get(), actionId);
            }
        }

        // 4. Acquire Redis distributed lock keyed on business actionId + watchdog renewal
        String ownerToken = UUID.randomUUID().toString();
        boolean acquired = lockService.tryAcquireLock(actionId, ownerToken, writeLockTtl);
        if (!acquired) {
            return ToolExecutionResult.fail(callId, approval.toolName(),
                    "并发写操作被分布式锁拦截（相同业务操作正在执行中）：" + actionId, 0);
        }

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean ownershipLost = new AtomicBoolean(false);
        AtomicReference<String> activeExecutionId = new AtomicReference<>(null);
        Thread watchdog = startLockWatchdog(actionId, ownerToken, running, ownershipLost, activeExecutionId);

        try {
            // 5. Double-check after acquiring lock
            Optional<ToolExecutionResult> doubleCheckedRedis = lockService.getCachedIdempotentResult(idempKey);
            if (doubleCheckedRedis.isPresent()) {
                return doubleCheckedRedis.get();
            }
            Optional<ToolExecutionResult> doubleCheckedDb = checkExistingByIdempotencyKey(callId, idempKey);
            if (doubleCheckedDb.isPresent()) {
                return doubleCheckedDb.get();
            }
            if (!dryRun && crossRunDedupWindowSeconds > 0) {
                Optional<ToolExecutionRecord> crossRunHit = repository.findRecentSuccessfulByActionId(
                        actionId, Instant.now().minusSeconds(crossRunDedupWindowSeconds)
                );
                if (crossRunHit.isPresent()) {
                    return buildCrossRunDedupResult(callId, approval, crossRunHit.get(), actionId);
                }
            }

            // 6. Insert PENDING record and transition to EXECUTING before calling external tool
            String executionId = "exec-" + UUID.randomUUID().toString().substring(0, 8);
            Instant now = Instant.now();
            ToolExecutionRecord pending = new ToolExecutionRecord(
                    executionId,
                    approval.runId(),
                    approval.approvalId(),
                    actionId,
                    idempKey,
                    approval.toolName(),
                    approval.arguments() == null ? Map.of() : approval.arguments(),
                    ToolExecutionStatus.PENDING,
                    0,
                    null,
                    null,
                    null,
                    now,
                    null,
                    now
            );
            repository.insertToolExecution(pending);
            boolean startedExec = repository.transitionToolExecutionStatus(
                    executionId, ToolExecutionStatus.PENDING, ToolExecutionStatus.EXECUTING,
                    null, null, null, false
            );
            if (!startedExec) {
                return ToolExecutionResult.fail(callId, approval.toolName(),
                        "无法进入 EXECUTING 状态，拒绝执行：executionId=" + executionId, 0);
            }
            activeExecutionId.set(executionId);

            // 7. Execute real/simulated external tool (or isolated dry-run for Eval)
            try {
                ToolExecutionResult result;
                if (dryRun) {
                    result = ToolExecutionResult.ok(
                            callId,
                            approval.toolName(),
                            "[EVAL DRY-RUN] 隔离评测模拟执行高危写操作（未触碰真实基础设施）：" + approval.toolName(),
                            Map.of(
                                    "dryRun", true,
                                    "tool", approval.toolName(),
                                    "arguments", approval.arguments() == null ? Map.of() : approval.arguments(),
                                    "status", "DRY_RUN_SIMULATED"
                            ),
                            1L
                    );
                } else {
                    OpsTool tool = toolRegistry.findByName(approval.toolName())
                            .orElseThrow(() -> new IllegalStateException("未知工具：" + approval.toolName()));
                    result = tool.execute(callId, approval.arguments());
                }
                if (result.success()) {
                    boolean transitioned = repository.transitionToolExecutionStatus(
                            executionId, ToolExecutionStatus.EXECUTING, ToolExecutionStatus.SUCCESS,
                            result, null, null, false
                    );
                    if (transitioned) {
                        lockService.storeIdempotentResult(idempKey, result, IDEMPOTENCY_TTL);
                        return result;
                    }
                    log.warn("Execution status ownership lost before SUCCESS commit (likely marked UNKNOWN/reconciled): executionId={}, ownershipLostFlag={}",
                            executionId, ownershipLost.get());
                    return ToolExecutionResult.fail(
                            callId,
                            approval.toolName(),
                            "写入返回但执行记录状态已变更（可能已被对账或转 UNKNOWN），拒绝覆盖缓存，请核实 executionId=" + executionId,
                            result.latencyMs()
                    );
                } else {
                    boolean transitioned = repository.transitionToolExecutionStatus(
                            executionId, ToolExecutionStatus.EXECUTING, ToolExecutionStatus.FAILED,
                            result, result.errorMessage(), null, true
                    );
                    if (!transitioned) {
                        log.warn("Execution status ownership lost before FAILED commit: executionId={}", executionId);
                    }
                }
                return result;
            } catch (RuntimeException ex) {
                // External side effect may have occurred before exception/timeout -> mark UNKNOWN
                String err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                String note = "外部调用异常中断，结果未知，已标记 UNKNOWN 等待对账后决定是否重试";
                boolean transitioned = repository.transitionToolExecutionStatus(
                        executionId, ToolExecutionStatus.EXECUTING, ToolExecutionStatus.UNKNOWN,
                        null, err, note, true
                );
                if (!transitioned) {
                    log.warn("Execution status already changed before UNKNOWN transition: executionId={}", executionId);
                }
                log.error("Tool execution transitioned to UNKNOWN: executionId={}, tool={}, err={}",
                        executionId, approval.toolName(), err);
                return ToolExecutionResult.fail(callId, approval.toolName(),
                        "高危写操作执行中断（status=UNKNOWN）：" + err + "；为防重复处置，请先对账确认目标状态。", 0);
            }
        } finally {
            running.set(false);
            watchdog.interrupt();
            lockService.releaseLock(actionId, ownerToken);
        }
    }

    private Optional<ToolExecutionResult> checkExistingByIdempotencyKey(String callId, String idempKey) {
        Optional<ToolExecutionRecord> existingOpt = repository.findToolExecutionByIdempotencyKey(idempKey);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        ToolExecutionRecord existing = existingOpt.get();
        if (existing.status() == ToolExecutionStatus.SUCCESS && existing.result() != null) {
            lockService.storeIdempotentResult(idempKey, existing.result(), IDEMPOTENCY_TTL);
            return Optional.of(existing.result());
        }
        if (existing.status() == ToolExecutionStatus.UNKNOWN) {
            ToolExecutionReconciler.ReconciliationOutcome outcome = reconciler.reconcileUnknown(existing);
            if (outcome.resolved() && outcome.reconciledResult() != null) {
                repository.transitionToolExecutionStatus(
                        existing.executionId(), ToolExecutionStatus.UNKNOWN, ToolExecutionStatus.SUCCESS,
                        outcome.reconciledResult(), null, outcome.note(), false
                );
                lockService.storeIdempotentResult(idempKey, outcome.reconciledResult(), IDEMPOTENCY_TTL);
                return Optional.of(outcome.reconciledResult());
            }
            return Optional.of(ToolExecutionResult.fail(
                    callId,
                    existing.toolName(),
                    "上次高危执行处于 UNKNOWN 状态且无法自动确认结果，已拦截重复执行，请人工核实：" + outcome.note(),
                    0
            ));
        }
        if (existing.status() == ToolExecutionStatus.EXECUTING) {
            return Optional.of(ToolExecutionResult.fail(
                    callId,
                    existing.toolName(),
                    "该操作当前正在执行中（executionId=" + existing.executionId() + "），已拦截重复提交",
                    0
            ));
        }
        return Optional.empty();
    }

    private ToolExecutionResult buildCrossRunDedupResult(
            String callId,
            ApprovalRequest approval,
            ToolExecutionRecord prior,
            String actionId
    ) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (prior.result() != null && prior.result().data() != null) {
            data.putAll(prior.result().data());
        }
        data.put("deduplicated", true);
        data.put("actionId", actionId);
        data.put("originalExecutionId", prior.executionId());
        data.put("originalRunId", prior.runId());

        String summary = (prior.result() != null ? prior.result().summary() : "已执行")
                + " [跨 Run 幂等命中，复用 " + prior.runId() + " 执行结果]";
        ToolExecutionResult dedupResult = ToolExecutionResult.ok(callId, approval.toolName(), summary, data, 0L);

        // Record the deduplicated execution fact for this run as well (no external side effect!)
        if (repository.findToolExecutionByIdempotencyKey(approval.idempotencyKey()).isEmpty()) {
            Instant now = Instant.now();
            repository.insertToolExecution(new ToolExecutionRecord(
                    "exec-" + UUID.randomUUID().toString().substring(0, 8),
                    approval.runId(),
                    approval.approvalId(),
                    actionId,
                    approval.idempotencyKey(),
                    approval.toolName(),
                    approval.arguments() == null ? Map.of() : approval.arguments(),
                    ToolExecutionStatus.SUCCESS,
                    0,
                    dedupResult,
                    null,
                    "跨 Run 业务幂等去重命中 originalExecutionId=" + prior.executionId(),
                    now,
                    now,
                    now
            ));
        }
        lockService.storeIdempotentResult(approval.idempotencyKey(), dedupResult, IDEMPOTENCY_TTL);
        log.info("Cross-run action dedup hit: actionId={}, currentRun={}, originalRun={}",
                actionId, approval.runId(), prior.runId());
        return dedupResult;
    }

    private Thread startLockWatchdog(
            String lockKey,
            String ownerToken,
            AtomicBoolean running,
            AtomicBoolean ownershipLost,
            AtomicReference<String> activeExecutionId
    ) {
        long renewIntervalMs = Math.max(100L, writeLockTtl.toMillis() / 3);
        return Thread.ofVirtual().start(() -> {
            while (running.get()) {
                try {
                    Thread.sleep(renewIntervalMs);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (!running.get()) {
                    return;
                }
                try {
                    boolean renewed = lockService.renewLock(lockKey, ownerToken, writeLockTtl);
                    if (!renewed) {
                        ownershipLost.set(true);
                        log.warn("Lock watchdog lost Redis lock ownership for lockKey={}", lockKey);
                        return;
                    }
                    String execId = activeExecutionId.get();
                    if (execId != null) {
                        boolean touched = repository.touchToolExecutionHeartbeat(execId);
                        if (!touched) {
                            ownershipLost.set(true);
                            log.warn("Lock watchdog detected DB execution ownership lost for executionId={}", execId);
                            return;
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Lock watchdog renewal failed for lockKey={}: {}", lockKey, ex.getMessage());
                }
            }
        });
    }

    public static String buildBusinessActionId(String toolName, Map<String, Object> arguments) {
        TreeMap<String, String> canonical = new TreeMap<>();
        if (arguments != null) {
            arguments.forEach((k, v) -> canonical.put(k, String.valueOf(v)));
        }
        String raw = toolName + "|" + canonical;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return toolName + ":" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception ex) {
            return toolName + ":" + Math.abs(raw.hashCode());
        }
    }
}
