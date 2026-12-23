package com.opspilot.common.model;

import java.util.Map;

/**
 * Invocation request for a registered ops tool.
 */
public record ToolCallRequest(
        String callId,
        String toolName,
        Map<String, Object> arguments,
        String idempotencyKey
) {
    public ToolCallRequest {
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }
}
