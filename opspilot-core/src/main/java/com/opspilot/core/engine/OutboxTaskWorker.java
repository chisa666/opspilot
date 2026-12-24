package com.opspilot.core.engine;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.core.persistence.RunStateRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable Transactional Outbox worker with lease-based multi-instance claiming,
 * expired-lease takeover, boot recovery, and decided-approval reconciliation.
 */
@Component
public class OutboxTaskWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxTaskWorker.class);

    private final RunStateRepository repository;
    private final AgentOrchestrator orchestrator;
    private final long leaseSeconds;
    private final boolean enabled;
    private final String workerId;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public OutboxTaskWorker(
            RunStateRepository repository,
            AgentOrchestrator orchestrator,
            @Value("${opspilot.outbox.lease-seconds:60}") long leaseSeconds,
            @Value("${opspilot.outbox.enabled:true}") boolean enabled
    ) {
        this.repository = repository;
        this.orchestrator = orchestrator;
        this.leaseSeconds = Math.max(5L, leaseSeconds);
        this.enabled = enabled;
        String pid = ManagementFactory.getRuntimeMXBean().getName().replaceAll("[^a-zA-Z0-9-]", "");
        this.workerId = "worker-" + pid + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        if (!enabled) {
            return;
        }
        executor.submit(() -> {
            try {
                int markedUnknown = repository.markStaleExecutingAsUnknown(Instant.now().minusSeconds(leaseSeconds));
                if (markedUnknown > 0) {
                    log.warn("Startup recovery marked {} stale EXECUTING tool records as UNKNOWN", markedUnknown);
                }
                int processed = reconcileAndProcessOnce();
                if (processed > 0) {
                    log.info("Startup recovery drained {} pending outbox tasks", processed);
                }
            } catch (Exception ex) {
                log.warn("Startup outbox recovery encountered error: {}", ex.getMessage());
            }
        });
    }

    @Scheduled(fixedDelayString = "${opspilot.outbox.poll-interval-ms:1500}")
    public void scheduledPoll() {
        if (!enabled) {
            return;
        }
        if (draining.compareAndSet(false, true)) {
            try {
                reconcileAndProcessOnce();
            } finally {
                draining.set(false);
            }
        }
    }

    public void triggerImmediateDrain() {
        if (!enabled) {
            return;
        }
        executor.submit(() -> {
            try {
                reconcileAndProcessOnce();
            } catch (Exception ex) {
                log.warn("Immediate outbox drain failed: {}", ex.getMessage());
            }
        });
    }

    public int reconcileAndProcessOnce() {
        reconcileMissingOutboxForDecidedApprovals();
        return processBatchWithWorkerId(this.workerId);
    }

    public int processBatchWithWorkerId(String customWorkerId) {
        List<OutboxTask> claimable = repository.findClaimableOutboxTasks(10);
        int processed = 0;
        for (OutboxTask task : claimable) {
            Instant leaseUntil = Instant.now().plusSeconds(leaseSeconds);
            if (!repository.tryClaimOutboxTask(task.taskId(), customWorkerId, leaseUntil)) {
                continue;
            }
            processed++;
            try {
                if (ApprovalService.TASK_TYPE_APPROVAL_RESUME.equals(task.taskType())) {
                    orchestrator.executeApprovedOutboxTask(task);
                }
                repository.markOutboxCompleted(task.taskId(), customWorkerId);
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                log.error("Outbox task execution failed: taskId={}, approvalId={}, err={}",
                        task.taskId(), task.approvalId(), msg);
                repository.markOutboxRetryOrFailed(task.taskId(), customWorkerId, msg);
            }
        }
        return processed;
    }

    public boolean tryClaimTask(String taskId, String customWorkerId, Instant leaseUntil) {
        return repository.tryClaimOutboxTask(taskId, customWorkerId, leaseUntil);
    }

    public int reconcileMissingOutboxForDecidedApprovals() {
        List<ApprovalRequest> orphans = repository.findDecidedApprovalsMissingOutbox(20);
        int repaired = 0;
        for (ApprovalRequest approval : orphans) {
            try {
                boolean approved = "APPROVED".equalsIgnoreCase(approval.status());
                Instant now = Instant.now();
                repository.insertOutboxTask(new OutboxTask(
                        "obx-" + UUID.randomUUID().toString().substring(0, 8),
                        ApprovalService.TASK_TYPE_APPROVAL_RESUME,
                        approval.runId(),
                        approval.approvalId(),
                        Map.of(
                                "approved", approved,
                                "reviewer", "outbox-reconciler",
                                "comment", "repaired missing outbox row after crash"
                        ),
                        "PENDING",
                        null,
                        null,
                        0,
                        3,
                        null,
                        now,
                        now
                ));
                repaired++;
                log.warn("Reconciled missing outbox task for approvalId={} runId={}",
                        approval.approvalId(), approval.runId());
            } catch (Exception ignored) {
                // Concurrent instance may have already repaired this approval_id (UNIQUE constraint)
            }
        }
        return repaired;
    }

    public String workerId() {
        return workerId;
    }

    @PreDestroy
    public void shutdown() {
        executor.close();
    }
}
