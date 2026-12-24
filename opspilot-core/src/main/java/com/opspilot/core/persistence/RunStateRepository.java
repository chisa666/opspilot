package com.opspilot.core.persistence;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.RunSummary;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable persistence contract for Agent runs, versioned StateGraph checkpoints,
 * HITL approvals, transactional outbox tasks, and protected tool execution records.
 */
public interface RunStateRepository {

    void upsertRun(GraphState state);

    void updateRunStatus(String runId, RunStatus status);

    Optional<GraphState> findRunById(String runId);

    List<RunSummary> listRecentRuns(int limit);

    int nextCheckpointVersion(String runId);

    void saveCheckpoint(CheckpointRecord checkpoint);

    List<CheckpointRecord> findCheckpointsByRunId(String runId);

    Optional<CheckpointRecord> findLatestCheckpoint(String runId);

    void saveApproval(ApprovalRequest approval);

    boolean atomicUpdateApprovalStatus(
            String approvalId,
            String expectedStatus,
            String newStatus,
            String reviewer,
            String comment
    );

    Optional<ApprovalRequest> findApprovalById(String approvalId);

    Optional<ApprovalRequest> findApprovalByIdempotencyKey(String idempotencyKey);

    List<ApprovalRequest> listApprovals(int limit);

    List<ApprovalRequest> listApprovalsByRunId(String runId);

    // ===== Transactional Outbox Tasks =====

    void insertOutboxTask(OutboxTask task);

    Optional<OutboxTask> findOutboxTaskByApprovalId(String approvalId);

    List<OutboxTask> findClaimableOutboxTasks(int limit);

    boolean tryClaimOutboxTask(String taskId, String workerId, Instant leaseUntil);

    boolean renewOutboxLease(String taskId, String workerId, Instant newLeaseUntil);

    void markOutboxCompleted(String taskId, String workerId);

    void markOutboxRetryOrFailed(String taskId, String workerId, String errorMessage);

    List<OutboxTask> listRecentOutboxTasks(int limit);

    List<ApprovalRequest> findDecidedApprovalsMissingOutbox(int limit);

    // ===== Durable Tool Execution Records =====

    void insertToolExecution(ToolExecutionRecord record);

    Optional<ToolExecutionRecord> findToolExecutionById(String executionId);

    Optional<ToolExecutionRecord> findToolExecutionByIdempotencyKey(String idempotencyKey);

    Optional<ToolExecutionRecord> findRecentSuccessfulByActionId(String actionId, Instant since);

    List<ToolExecutionRecord> findToolExecutionsByRunId(String runId);

    List<ToolExecutionRecord> findToolExecutionsByStatus(ToolExecutionStatus status, int limit);

    boolean transitionToolExecutionStatus(
            String executionId,
            ToolExecutionStatus expectedStatus,
            ToolExecutionStatus newStatus,
            ToolExecutionResult result,
            String errorMessage,
            String reconcileNote,
            boolean incrementRetry
    );

    int markStaleExecutingAsUnknown(Instant staleBefore);

    boolean touchToolExecutionHeartbeat(String executionId);

    String backendMode();
}
