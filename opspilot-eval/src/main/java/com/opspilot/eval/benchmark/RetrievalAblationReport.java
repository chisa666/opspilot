package com.opspilot.eval.benchmark;

import java.util.List;

/**
 * Suite 1: Independent Tool RAG retrieval ablation report (no LLM involvement).
 * Evaluates Recall@K, Precision@K, MRR, NDCG@K, latency, and schema tokens across retrieval strategies.
 */
public record RetrievalAblationReport(
        int totalCases,
        int distinctToolCount,
        int holdoutCases,
        int topK,
        String activeEmbeddingProvider,
        List<StrategyMetrics> strategies
) {
    public record StrategyMetrics(
            String strategy,
            String embeddingProvider,
            int topK,
            double recallAtK,
            double precisionAtK,
            double mrr,
            double ndcgAtK,
            double holdoutRecallAtK,
            double holdoutMrr,
            double holdoutNdcgAtK,
            double avgLatencyMs,
            double avgSchemaTokens
    ) {
    }
}
