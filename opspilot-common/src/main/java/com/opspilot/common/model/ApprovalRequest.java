package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Pending Human-in-the-Loop approval gate created when a HIGH_RISK_WRITE tool is proposed.
 */
public record ApprovalRequest(
        String approvalId,
        String runId,
        String checkpointId,
        String toolName,
        Map<String, Object> arguments,
        ToolRiskLevel riskLevel,
        String reason,
        String idempotencyKey,
        String status,
        Instant createdAt
) {
}
