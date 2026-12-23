package com.opspilot.core.llm;

import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;

import java.util.List;

/**
 * Pluggable LLM reasoning adapter (zero-key simulator or real OpenAI-compatible model).
 */
public interface LlmClient {
    LlmResponse planNext(GraphState state, List<ToolDescriptor> availableTools);

    String mode();
}
