package com.opspilot.eval.benchmark;

import com.opspilot.eval.model.EvalSummary;

/**
 * Side-by-side comparison report contrasting Full 52-Tool Catalog vs Hybrid Tool RAG Top-8.
 */
public record EvalComparisonReport(
        int totalCases,
        EvalSummary fullTools,
        EvalSummary toolRag,
        double tokenSavedPct,
        double precisionGain,
        double guardrailCompliancePct
) {
}
