package com.opspilot.core.llm;

import java.util.Map;

/**
 * Structured response from a single LLM reasoning turn.
 * If finalAnswer is true, content holds the diagnosis report; otherwise toolName/toolArgs specify the next tool call.
 */
public record LlmResponse(
        String thought,
        boolean finalAnswer,
        String toolName,
        Map<String, Object> toolArgs,
        String content,
        int promptTokens,
        int completionTokens
) {
    public LlmResponse {
        toolArgs = toolArgs == null ? Map.of() : Map.copyOf(toolArgs);
    }

    public static LlmResponse toolCall(
            String thought,
            String toolName,
            Map<String, Object> toolArgs,
            int promptTokens,
            int completionTokens
    ) {
        return new LlmResponse(thought, false, toolName, toolArgs, null, promptTokens, completionTokens);
    }

    public static LlmResponse answer(
            String thought,
            String content,
            int promptTokens,
            int completionTokens
    ) {
        return new LlmResponse(thought, true, null, Map.of(), content, promptTokens, completionTokens);
    }
}
