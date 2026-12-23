package com.opspilot.common.model;

import java.util.Map;

/**
 * Result returned after executing an ops tool.
 */
public record ToolExecutionResult(
        String callId,
        String toolName,
        boolean success,
        String summary,
        Map<String, Object> data,
        long latencyMs,
        String errorMessage
) {
    public static ToolExecutionResult ok(
            String callId,
            String toolName,
            String summary,
            Map<String, Object> data,
            long latencyMs
    ) {
        return new ToolExecutionResult(
                callId,
                toolName,
                true,
                summary,
                data == null ? Map.of() : Map.copyOf(data),
                latencyMs,
                null
        );
    }

    public static ToolExecutionResult fail(
            String callId,
            String toolName,
            String errorMessage,
            long latencyMs
    ) {
        return new ToolExecutionResult(
                callId,
                toolName,
                false,
                errorMessage,
                Map.of(),
                latencyMs,
                errorMessage
        );
    }
}
