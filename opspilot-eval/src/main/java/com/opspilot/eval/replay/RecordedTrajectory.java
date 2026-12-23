package com.opspilot.eval.replay;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.ToolExecutionResult;

import java.time.Instant;
import java.util.List;

/**
 * Deterministic snapshot of an Agent execution trajectory used for offline Record & Replay.
 */
public record RecordedTrajectory(
        String runId,
        String incidentId,
        String serviceName,
        String alertMessage,
        List<String> routedTools,
        List<ToolExecutionResult> toolObservations,
        List<ApprovalRequest> approvals,
        String finalReport,
        int totalTokens,
        Instant recordedAt
) {
}
