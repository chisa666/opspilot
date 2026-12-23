package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;

import java.util.List;
import java.util.Map;

/**
 * Durable or in-memory event log backing SSE Last-Event-ID replay.
 */
public interface EventStreamStore {

    AgentEvent append(String runId, AgentEventType type, String node, Map<String, Object> payload);

    List<AgentEvent> readAfter(String runId, String lastEventId);

    List<AgentEvent> readAll(String runId);

    String backendMode();

    static long parseSequence(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0L;
        }
        int dash = lastEventId.lastIndexOf('-');
        String tail = dash >= 0 ? lastEventId.substring(dash + 1) : lastEventId;
        try {
            return Long.parseLong(tail.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
