package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

/**
 * Single-instance in-memory event broadcaster used when Redis is disabled.
 */
@Component
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryEventBroadcaster implements EventBroadcaster {

    private volatile Consumer<AgentEvent> listener;

    @Override
    public void broadcast(AgentEvent event) {
        Consumer<AgentEvent> l = this.listener;
        if (l != null) {
            l.accept(event);
        }
    }

    @Override
    public void registerListener(Consumer<AgentEvent> listener) {
        this.listener = listener;
    }

    @Override
    public String mode() {
        return "local-in-memory";
    }
}
