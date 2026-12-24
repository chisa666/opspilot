package com.opspilot.eval.benchmark;

import java.util.List;

/**
 * Suite 3: Deterministic engineering reliability & safety regression report.
 */
public record ReliabilityEvalReport(
        int totalChecks,
        int passedChecks,
        double passRatePct,
        List<CheckResult> checks
) {
    public record CheckResult(
            String name,
            boolean passed,
            long latencyMs,
            String detail
    ) {
    }
}
