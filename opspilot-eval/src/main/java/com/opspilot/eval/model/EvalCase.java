package com.opspilot.eval.model;

import java.util.List;
import java.util.Map;

/**
 * Benchmark test case used for automated Agent evaluation.
 */
public record EvalCase(
        String caseId,
        String incidentId,
        String alertMessage,
        String expectedRootCauseKeyword,
        List<String> expectedTools,
        String expectedRemediationTool,
        Map<String, Object> metadata
) {
}
