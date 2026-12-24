package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages live SSE subscribers with:
 * - Cross-instance fan-out via EventBroadcaster (local in-memory or Redis Pub/Sub)
 * - Durable history & Last-Event-ID replay via EventStreamStore (in-memory or Redis Stream)
 * - Per-subscriber monotonic sequence deduplication for duplicate-free replay-to-live handoff
 * - Periodic keepalive heartbeats & dead-emitter / empty-key pruning
 */
@Component
public class SseEventHub {

    private static final Logger log = LoggerFactory.getLogger(SseEventHub.class);
    private static final long SSE_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final int MAX_REPLAY_BUFFER_SIZE = 500;

    private final EventStreamStore streamStore;
    private final EventBroadcaster broadcaster;
    private final Map<String, CopyOnWriteArrayList<SubscriberEntry>> emitters = new ConcurrentHashMap<>();

    public SseEventHub(EventStreamStore streamStore, EventBroadcaster broadcaster) {
        this.streamStore = streamStore;
        this.broadcaster = broadcaster;
        this.broadcaster.registerListener(this::deliverLocal);
    }

    public AgentEvent publish(String runId, AgentEventType type, String node, Map<String, Object> payload) {
        AgentEvent event = streamStore.append(runId, type, node, payload);
        broadcaster.broadcast(event);
        return event;
    }

    public void deliverLocal(AgentEvent event) {
        if (event == null || event.runId() == null) {
            return;
        }
        CopyOnWriteArrayList<SubscriberEntry> subs = emitters.get(event.runId());
        if (subs == null || subs.isEmpty()) {
            return;
        }
        for (SubscriberEntry entry : subs) {
            if (!deliverToEntry(entry, event)) {
                subs.remove(entry);
            }
        }
        if (subs.isEmpty()) {
            emitters.remove(event.runId(), subs);
        }
    }

    public SseEmitter subscribe(String runId, String lastEventId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        long initialSeq = EventStreamStore.parseSequence(lastEventId);
        SubscriberEntry entry = new SubscriberEntry(emitter, new AtomicLong(initialSeq));

        CopyOnWriteArrayList<SubscriberEntry> subs = emitters.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        // Registered with replaying=true BEFORE readAfter so concurrent live events are buffered,
        // never advancing lastSentSeq ahead of older replay history.
        subs.add(entry);

        Runnable cleanup = () -> removeEntry(runId, subs, entry);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        List<AgentEvent> missed = streamStore.readAfter(runId, lastEventId);
        boolean ok = true;
        synchronized (entry) {
            for (AgentEvent event : missed) {
                if (!sendIfNewer(entry, event)) {
                    ok = false;
                    break;
                }
            }
            if (ok && !entry.pendingBuffer.isEmpty()) {
                entry.pendingBuffer.sort(Comparator.comparingLong(AgentEvent::sequence));
                for (AgentEvent buffered : entry.pendingBuffer) {
                    if (!sendIfNewer(entry, buffered)) {
                        ok = false;
                        break;
                    }
                }
            }
            entry.pendingBuffer.clear();
            entry.replaying = false;
        }
        if (!ok) {
            cleanup.run();
        }
        return emitter;
    }

    @Scheduled(fixedDelay = 25000)
    public void sendHeartbeatsAndPrune() {
        for (Map.Entry<String, CopyOnWriteArrayList<SubscriberEntry>> mapEntry : emitters.entrySet()) {
            String runId = mapEntry.getKey();
            CopyOnWriteArrayList<SubscriberEntry> subs = mapEntry.getValue();
            for (SubscriberEntry entry : subs) {
                try {
                    synchronized (entry) {
                        entry.emitter.send(SseEmitter.event().comment("keepalive"));
                    }
                } catch (Exception ex) {
                    subs.remove(entry);
                    log.debug("Pruned dead SSE emitter for runId={}", runId);
                }
            }
            if (subs.isEmpty()) {
                emitters.remove(runId, subs);
            }
        }
    }

    private boolean deliverToEntry(SubscriberEntry entry, AgentEvent event) {
        synchronized (entry) {
            if (entry.replaying) {
                if (entry.pendingBuffer.size() < MAX_REPLAY_BUFFER_SIZE) {
                    entry.pendingBuffer.add(event);
                }
                return true;
            }
            return sendIfNewer(entry, event);
        }
    }

    private boolean sendIfNewer(SubscriberEntry entry, AgentEvent event) {
        if (event.sequence() <= entry.lastSentSeq.get()) {
            return true; // Duplicate or out-of-order already sent -> skip silently
        }
        try {
            entry.emitter.send(SseEmitter.event()
                    .id(event.eventId())
                    .name(event.type().name())
                    .data(event));
            entry.lastSentSeq.set(event.sequence());
            return true;
        } catch (IOException | IllegalStateException ex) {
            return false;
        }
    }

    private void removeEntry(String runId, CopyOnWriteArrayList<SubscriberEntry> subs, SubscriberEntry entry) {
        subs.remove(entry);
        if (subs.isEmpty()) {
            emitters.remove(runId, subs);
        }
    }

    public List<AgentEvent> getHistory(String runId) {
        return streamStore.readAll(runId);
    }

    public List<AgentEvent> readAfter(String runId, String lastEventId) {
        return streamStore.readAfter(runId, lastEventId);
    }

    public int activeSubscriberCount() {
        int total = 0;
        for (CopyOnWriteArrayList<SubscriberEntry> subs : emitters.values()) {
            total += subs.size();
        }
        return total;
    }

    public String backendMode() {
        return streamStore.backendMode();
    }

    public String broadcastMode() {
        return broadcaster.mode();
    }

    private static final class SubscriberEntry {
        final SseEmitter emitter;
        final AtomicLong lastSentSeq;
        boolean replaying = true;
        final List<AgentEvent> pendingBuffer = new ArrayList<>();

        SubscriberEntry(SseEmitter emitter, AtomicLong lastSentSeq) {
            this.emitter = emitter;
            this.lastSentSeq = lastSentSeq;
        }
    }
}
