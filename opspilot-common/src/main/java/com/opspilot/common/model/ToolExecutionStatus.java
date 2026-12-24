package com.opspilot.common.model;

/**
 * Durable lifecycle states for protected write tool executions.
 * UNKNOWN means the external side effect may have occurred before a crash/timeout;
 * blind retries are forbidden until reconciliation confirms target state.
 */
public enum ToolExecutionStatus {
    PENDING,
    EXECUTING,
    SUCCESS,
    FAILED,
    UNKNOWN
}
