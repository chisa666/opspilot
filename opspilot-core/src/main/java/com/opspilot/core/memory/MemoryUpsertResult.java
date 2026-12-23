package com.opspilot.core.memory;

import com.opspilot.common.model.IncidentMemory;

import java.util.List;

/**
 * Outcome of recording a long-term memory with automatic conflict detection and superseding.
 */
public record MemoryUpsertResult(
        IncidentMemory savedMemory,
        List<String> supersededMemoryIds,
        boolean conflictResolved
) {
}
