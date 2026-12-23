package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Snapshot of GraphState persisted at each StateGraph node transition.
 */
public record CheckpointRecord(
        String checkpointId,
        String runId,
        int stepNumber,
        String nodeName,
        Map<String, Object> stateSnapshot,
        Instant createdAt
) {
}
