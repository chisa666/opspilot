package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages live SSE subscribers while delegating durable history & Last-Event-ID replay to EventStreamStore
 * (in-memory ring buffer locally, Redis Stream in docker profile).
 */
@Component
public class SseEventHub {

    private static final Logger log = LoggerFactory.getLogger(SseEventHub.class);
    private static final long SSE_TIMEOUT_MS = 10 * 60 * 1000L;

    private final EventStreamStore streamStore;
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public SseEventHub(EventStreamStore streamStore) {
        this.streamStore = streamStore;
    }

    public AgentEvent publish(String runId, AgentEventType type, String node, Map<String, Object> payload) {
        AgentEvent event = streamStore.append(runId, type, node, payload);
        CopyOnWriteArrayList<SseEmitter> subs = emitters.get(runId);
        if (subs != null) {
            for (SseEmitter emitter : subs) {
                try {
                    send(emitter, event);
                } catch (Exception ex) {
                    subs.remove(emitter);
                    log.debug("Removed closed SSE emitter for runId={}", runId);
                }
            }
        }
        return event;
    }

    public SseEmitter subscribe(String runId, String lastEventId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> subs = emitters.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        subs.add(emitter);

        emitter.onCompletion(() -> subs.remove(emitter));
        emitter.onTimeout(() -> subs.remove(emitter));
        emitter.onError(e -> subs.remove(emitter));

        List<AgentEvent> missed = streamStore.readAfter(runId, lastEventId);
        for (AgentEvent event : missed) {
            try {
                send(emitter, event);
            } catch (IOException ex) {
                subs.remove(emitter);
                break;
            }
        }
        return emitter;
    }

    public List<AgentEvent> getHistory(String runId) {
        return streamStore.readAll(runId);
    }

    public List<AgentEvent> readAfter(String runId, String lastEventId) {
        return streamStore.readAfter(runId, lastEventId);
    }

    public String backendMode() {
        return streamStore.backendMode();
    }

    private void send(SseEmitter emitter, AgentEvent event) throws IOException {
        emitter.send(SseEmitter.event()
                .id(event.eventId())
                .name(event.type().name())
                .data(event));
    }
}
