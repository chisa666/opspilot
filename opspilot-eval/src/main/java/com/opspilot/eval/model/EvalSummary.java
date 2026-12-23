package com.opspilot.eval.model;

import java.time.Instant;
import java.util.List;

/**
 * Aggregated metrics produced by an Eval benchmark run.
 */
public record EvalSummary(
        String evalId,
        String suiteName,
        String modeTag,
        int totalCases,
        int passedCases,
        double passRate,
        double avgToolPrecision,
        double avgToolRecall,
        double avgTokens,
        double avgLatencyMs,
        List<EvalResult> results,
        Instant createdAt
) {
}
