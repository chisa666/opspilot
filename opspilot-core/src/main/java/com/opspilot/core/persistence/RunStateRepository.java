package com.opspilot.core.persistence;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.RunSummary;

import java.util.List;
import java.util.Optional;

/**
 * Durable persistence contract for Agent runs, StateGraph checkpoints, and HITL approvals.
 */
public interface RunStateRepository {

    void upsertRun(GraphState state);

    Optional<GraphState> findRunById(String runId);

    List<RunSummary> listRecentRuns(int limit);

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

    List<ApprovalRequest> listApprovals(int limit);

    List<ApprovalRequest> listApprovalsByRunId(String runId);

    String backendMode();
}
