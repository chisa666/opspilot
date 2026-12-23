package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Long-term layered memory entry (EPISODIC, SEMANTIC, or POSTMORTEM) stored in pgvector/H2.
 * Supports conflict resolution via supersededBy + active flag.
 */
public record IncidentMemory(
        String memoryId,
        String serviceName,
        String memoryType,
        String title,
        String content,
        Map<String, Object> metadata,
        String supersededBy,
        boolean active,
        double similarityScore,
        Instant createdAt,
        Instant updatedAt
) {
}
