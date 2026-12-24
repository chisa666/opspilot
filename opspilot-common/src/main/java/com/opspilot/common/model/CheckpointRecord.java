package com.opspilot.common.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.Map;

/**
 * Snapshot of GraphState persisted at each StateGraph node transition with a monotonic per-run version.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CheckpointRecord(
        String checkpointId,
        String runId,
        int version,
        int stepNumber,
        String nodeName,
        Map<String, Object> stateSnapshot,
        Instant createdAt
) {
    public CheckpointRecord(
            String checkpointId,
            String runId,
            int stepNumber,
            String nodeName,
            Map<String, Object> stateSnapshot,
            Instant createdAt
    ) {
        this(checkpointId, runId, 0, stepNumber, nodeName, stateSnapshot, createdAt);
    }
}
