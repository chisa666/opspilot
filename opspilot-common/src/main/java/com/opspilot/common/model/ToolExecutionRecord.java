package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Durable database fact record for a protected write tool execution.
 * Complements Redis locks with cross-run business deduplication (actionId) and UNKNOWN-state reconciliation.
 */
public record ToolExecutionRecord(
        String executionId,
        String runId,
        String approvalId,
        String actionId,
        String idempotencyKey,
        String toolName,
        Map<String, Object> arguments,
        ToolExecutionStatus status,
        int retryCount,
        ToolExecutionResult result,
        String errorMessage,
        String reconcileNote,
        Instant startedAt,
        Instant finishedAt,
        Instant updatedAt
) {
}
