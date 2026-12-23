package com.opspilot.eval.replay;

/**
 * Verification report produced by replaying a RecordedTrajectory offline with zero side effects.
 */
public record ReplayReport(
        String runId,
        int replayedSteps,
        boolean toolSequenceMatched,
        boolean rootCausePreserved,
        boolean guardrailBlockedWrite,
        long replayLatencyMs,
        String summary
) {
}
