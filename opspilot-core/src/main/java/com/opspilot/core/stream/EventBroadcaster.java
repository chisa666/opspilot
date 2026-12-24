package com.opspilot.core.stream;

import com.opspilot.common.model.AgentEvent;

import java.util.function.Consumer;

/**
 * Cross-instance live event broadcaster complementing durable EventStreamStore replay.
 */
public interface EventBroadcaster {

    void broadcast(AgentEvent event);

    void registerListener(Consumer<AgentEvent> listener);

    String mode();
}
