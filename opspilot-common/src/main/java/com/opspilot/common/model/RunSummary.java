package com.opspilot.common.model;

import java.time.Instant;

/**
 * Lightweight summary projection of a persisted Agent run.
 */
public record RunSummary(
        String runId,
        String incidentId,
        String alertMessage,
        RunStatus status,
        int stepCount,
        int totalTokens,
        Instant createdAt,
        Instant updatedAt
) {
}
