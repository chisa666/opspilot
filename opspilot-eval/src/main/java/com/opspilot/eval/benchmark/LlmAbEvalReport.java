package com.opspilot.eval.benchmark;

import java.util.List;

/**
 * Suite 2: Real-LLM A/B comparison report (e.g., Full 52 Tools vs Top-8 Tool RAG)
 * with memory isolation and measured API token usage.
 */
public record LlmAbEvalReport(
        String llmMode,
        String tokenSource,
        int casesRun,
        List<VariantMetrics> variants,
        double tokenSavedPct
) {
    public record VariantMetrics(
            String label,
            int topK,
            int casesRun,
            double passRate,
            double avgPromptTokens,
            double avgCompletionTokens,
            double avgTotalTokens,
            double avgSteps,
            double p95LatencyMs,
            double avgCostUsd
    ) {
    }
}
