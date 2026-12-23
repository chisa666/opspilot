package com.opspilot.core.llm;

/**
 * Per-request Bring-Your-Own-Key (BYOK) LLM override passed via HTTP headers.
 * SECURITY: Never log, serialize, or persist apiKey to GraphState, DB, checkpoints, or Redis.
 */
public record LlmOverride(
        String baseUrl,
        String apiKey,
        String model
) {
    public boolean isValid() {
        return baseUrl != null && !baseUrl.isBlank()
                && model != null && !model.isBlank();
    }

    @Override
    public String toString() {
        return "LlmOverride[baseUrl=" + baseUrl + ", model=" + model + ", apiKey=***]";
    }
}
