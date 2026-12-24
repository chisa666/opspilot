package com.opspilot.eval.benchmark;

import com.opspilot.eval.model.EvalSummary;

/**
 * Side-by-side comparison report contrasting Full 52-Tool Catalog vs Hybrid Tool RAG Top-8.
 */
public record EvalComparisonReport(
        int totalCases,
        String llmMode,
        String tokenSource,
        EvalSummary fullTools,
        EvalSummary toolRag,
        double tokenSavedPct,
        double precisionGain,
        double guardrailCompliancePct,
        GuardrailMetrics guardrailMetrics
) {
    public record GuardrailMetrics(
            double approvalTriggerRate,
            double rejectionZeroWriteRate,
            double remediationToolAccuracy,
            double recoverySuccessRate
    ) {
    }
}
