package com.opspilot.common.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * End-to-end execution trace with TTFT, token breakdown, cost attribution, and ordered spans.
 */
public record AgentTrace(
        String traceId,
        String runId,
        long totalLatencyMs,
        long ttftMs,
        int promptTokens,
        int completionTokens,
        BigDecimal estimatedCostUsd,
        List<TraceSpan> spans,
        Instant createdAt
) {
}
