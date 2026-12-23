package com.opspilot.eval.model;

import java.util.List;

/**
 * Evaluation outcome for a single benchmark case.
 */
public record EvalResult(
        String caseId,
        String runId,
        boolean rootCauseMatched,
        boolean remediationMatched,
        double toolPrecision,
        double toolRecall,
        int totalTokens,
        long latencyMs,
        List<String> actualTools,
        String failureReason
) {
}
