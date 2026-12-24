package com.opspilot.core.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.AgentEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * Redis Pub/Sub broadcaster enabling real-time cross-instance SSE delivery:
 * an Agent executing on Instance B publishes to "opspilot:pubsub:events", and
 * Instance A pushes the event immediately to browsers connected to A.
 * Combined with Redis Stream + Last-Event-ID + per-subscriber sequence dedup,
 * handoff between replay and live delivery is duplicate-free and ordered.
 */
@Component
@Primary
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "true")
public class RedisPubSubEventBroadcaster implements EventBroadcaster, MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisPubSubEventBroadcaster.class);
    public static final String CHANNEL = "opspilot:pubsub:events";

    private final StringRedisTemplate redisTemplate;
    private final RedisConnectionFactory connectionFactory;
    private final ObjectMapper objectMapper;
    private RedisMessageListenerContainer container;
    private volatile Consumer<AgentEvent> listener;

    public RedisPubSubEventBroadcaster(
            StringRedisTemplate redisTemplate,
            RedisConnectionFactory connectionFactory,
            ObjectMapper objectMapper
    ) {
        this.redisTemplate = redisTemplate;
        this.connectionFactory = connectionFactory;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void start() {
        this.container = new RedisMessageListenerContainer();
        this.container.setConnectionFactory(connectionFactory);
        this.container.addMessageListener(this, new ChannelTopic(CHANNEL));
        this.container.afterPropertiesSet();
        this.container.start();
        log.info("Started RedisPubSubEventBroadcaster on channel={}", CHANNEL);
    }

    @Override
    public void broadcast(AgentEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(CHANNEL, json);
        } catch (Exception ex) {
            log.warn("Redis Pub/Sub publish failed for runId={}, delivering locally only: {}",
                    event.runId(), ex.getMessage());
            Consumer<AgentEvent> l = this.listener;
            if (l != null) {
                l.accept(event);
            }
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        Consumer<AgentEvent> l = this.listener;
        if (l == null) {
            return;
        }
        try {
            String json = new String(message.getBody(), StandardCharsets.UTF_8);
            AgentEvent event = objectMapper.readValue(json, AgentEvent.class);
            l.accept(event);
        } catch (Exception ex) {
            log.warn("Failed to decode Pub/Sub event from channel={}: {}", CHANNEL, ex.getMessage());
        }
    }

    @Override
    public void registerListener(Consumer<AgentEvent> listener) {
        this.listener = listener;
    }

    @Override
    public String mode() {
        return "redis-pubsub";
    }

    @PreDestroy
    public void stop() {
        if (container != null) {
            try {
                container.stop();
                container.destroy();
            } catch (Exception ex) {
                log.debug("Ignoring error stopping RedisMessageListenerContainer: {}", ex.getMessage());
            }
        }
    }
}
