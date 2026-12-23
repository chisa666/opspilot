package com.opspilot.core.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.AgentEvent;
import com.opspilot.common.model.AgentEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Redis Stream-backed durable event store enabling cross-restart & multi-instance SSE Last-Event-ID replay.
 * Uses keys prefixed with "opspilot:" to coexist cleanly on the shared local Redis instance.
 */
@Component
@Primary
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "true")
public class RedisStreamEventStore implements EventStreamStore {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamEventStore.class);
    private static final String STREAM_PREFIX = "opspilot:stream:";
    private static final String SEQ_PREFIX = "opspilot:seq:";
    private static final long MAX_STREAM_LEN = 500L;
    private static final Duration TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisStreamEventStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public AgentEvent append(String runId, AgentEventType type, String node, Map<String, Object> payload) {
        String seqKey = SEQ_PREFIX + runId;
        String streamKey = STREAM_PREFIX + runId;

        Long seqVal = redisTemplate.opsForValue().increment(seqKey);
        long seq = seqVal == null ? 1L : seqVal;
        redisTemplate.expire(seqKey, TTL);

        AgentEvent event = AgentEvent.of(runId, seq, type, node, payload);
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.opsForStream().add(
                    StreamRecords.string(Map.of("seq", String.valueOf(seq), "event", json))
                            .withStreamKey(streamKey)
            );
            redisTemplate.opsForStream().trim(streamKey, MAX_STREAM_LEN, true);
            redisTemplate.expire(streamKey, TTL);
        } catch (Exception ex) {
            log.warn("Failed to append event to Redis Stream for runId={}: {}", runId, ex.getMessage());
        }
        return event;
    }

    @Override
    public List<AgentEvent> readAfter(String runId, String lastEventId) {
        long afterSeq = EventStreamStore.parseSequence(lastEventId);
        List<AgentEvent> all = readAll(runId);
        if (afterSeq <= 0) {
            return all;
        }
        return all.stream().filter(e -> e.sequence() > afterSeq).toList();
    }

    @Override
    public List<AgentEvent> readAll(String runId) {
        String streamKey = STREAM_PREFIX + runId;
        List<MapRecord<String, Object, Object>> records =
                redisTemplate.opsForStream().range(streamKey, Range.unbounded());
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<AgentEvent> events = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> rec : records) {
            Object jsonObj = rec.getValue().get("event");
            if (jsonObj == null) {
                continue;
            }
            try {
                events.add(objectMapper.readValue(String.valueOf(jsonObj), AgentEvent.class));
            } catch (Exception ex) {
                log.warn("Failed to deserialize event from Redis Stream key={}: {}", streamKey, ex.getMessage());
            }
        }
        return events;
    }

    @Override
    public String backendMode() {
        return "redis-stream";
    }
}
