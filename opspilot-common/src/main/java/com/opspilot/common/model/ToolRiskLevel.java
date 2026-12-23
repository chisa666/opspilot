package com.opspilot.common.model;

/**
 * Risk classification controlling guardrails and Human-in-the-Loop approval gates.
 */
public enum ToolRiskLevel {
    READ_ONLY,
    LOW_RISK_WRITE,
    HIGH_RISK_WRITE
}
