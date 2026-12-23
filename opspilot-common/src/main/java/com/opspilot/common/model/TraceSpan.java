package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Trace span capturing timing, token usage, and diagnostics for a single Agent step.
 */
public record TraceSpan(
        String spanId,
        String traceId,
        String parentSpanId,
        String spanType,
        String name,
        String status,
        long latencyMs,
        int promptTokens,
        int completionTokens,
        Map<String, Object> metadata,
        String errorMessage,
        Instant startedAt
) {
}
