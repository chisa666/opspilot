package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Immutable event envelope streamed over SSE and buffered for Last-Event-ID replay.
 */
public record AgentEvent(
        String eventId,
        String runId,
        long sequence,
        AgentEventType type,
        String node,
        Map<String, Object> payload,
        Instant timestamp
) {
    public static AgentEvent of(
            String runId,
            long sequence,
            AgentEventType type,
            String node,
            Map<String, Object> payload
    ) {
        return new AgentEvent(
                runId + "-" + sequence,
                runId,
                sequence,
                type,
                node,
                payload == null ? Map.of() : Map.copyOf(payload),
                Instant.now()
        );
    }
}
