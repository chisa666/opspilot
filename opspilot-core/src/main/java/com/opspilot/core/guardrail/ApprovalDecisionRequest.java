package com.opspilot.core.guardrail;

/**
 * Payload submitted by an operator when approving or rejecting a HIGH_RISK_WRITE tool call.
 */
public record ApprovalDecisionRequest(
        boolean approved,
        String reviewer,
        String comment
) {
}
