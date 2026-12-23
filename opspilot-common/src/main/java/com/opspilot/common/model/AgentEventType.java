package com.opspilot.common.model;

/**
 * Structured SSE event types pushed from the Agent runtime to clients.
 */
public enum AgentEventType {
    RUN_STARTED,
    NODE_ENTERED,
    THOUGHT,
    TOOL_ROUTED,
    TOOL_CALLED,
    TOOL_RESULT,
    APPROVAL_REQUIRED,
    APPROVAL_RESOLVED,
    TOKEN_DELTA,
    FINAL_ANSWER,
    RUN_COMPLETED,
    ERROR
}
