package com.opspilot.core.routing;

import com.opspilot.common.model.ToolDescriptor;

import java.util.List;

/**
 * Output of Hybrid Tool RAG routing, including per-tool ranking breakdown and Token savings metrics.
 */
public record ToolRouteResult(
        String query,
        List<ToolDescriptor> selectedTools,
        List<ScoredTool> rankings,
        int totalToolCount,
        int selectedToolCount,
        int fullCatalogEstimatedTokens,
        int routedEstimatedTokens,
        double tokenSavedPct
) {
    public record ScoredTool(
            String toolName,
            String category,
            String riskLevel,
            double bm25Score,
            double vectorScore,
            double rrfScore
    ) {
    }
}
