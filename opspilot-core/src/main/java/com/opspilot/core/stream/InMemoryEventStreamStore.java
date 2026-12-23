package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory ring-buffer event store used in local/test profile when Redis is excluded.
 */
@Component
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryEventStreamStore implements EventStreamStore {

    private static final int MAX_EVENTS_PER_RUN = 500;

    private final Map<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<AgentEvent>> history = new ConcurrentHashMap<>();

    @Override
    public AgentEvent append(String runId, AgentEventType type, String node, Map<String, Object> payload) {
        long seq = sequences.computeIfAbsent(runId, k -> new AtomicLong(0)).incrementAndGet();
        AgentEvent event = AgentEvent.of(runId, seq, type, node, payload);

        CopyOnWriteArrayList<AgentEvent> buffer = history.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        buffer.add(event);
        if (buffer.size() > MAX_EVENTS_PER_RUN) {
            buffer.remove(0);
        }
        return event;
    }

    @Override
    public List<AgentEvent> readAfter(String runId, String lastEventId) {
        long afterSeq = EventStreamStore.parseSequence(lastEventId);
        List<AgentEvent> buffered = history.getOrDefault(runId, new CopyOnWriteArrayList<>());
        List<AgentEvent> result = new ArrayList<>();
        for (AgentEvent event : buffered) {
            if (event.sequence() > afterSeq) {
                result.add(event);
            }
        }
        return result;
    }

    @Override
    public List<AgentEvent> readAll(String runId) {
        return List.copyOf(history.getOrDefault(runId, new CopyOnWriteArrayList<>()));
    }

    @Override
    public String backendMode() {
        return "in-memory";
    }
}
