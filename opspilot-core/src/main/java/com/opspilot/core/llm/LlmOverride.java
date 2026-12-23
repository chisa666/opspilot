package com.opspilot.core.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.net.URI;

/**
 * Per-request Bring-Your-Own-Key (BYOK) LLM endpoint passed via HTTP headers or JSON body.
 * SECURITY: Never log, serialize, or persist apiKey to GraphState, DB, checkpoints, or Redis.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LlmOverride(
        String providerName,
        String baseUrl,
        String apiKey,
        String model
) {
    public static LlmOverride of(String baseUrl, String apiKey, String model) {
        return new LlmOverride(null, baseUrl, apiKey, model);
    }

    public boolean isValid() {
        return baseUrl != null && !baseUrl.isBlank()
                && model != null && !model.isBlank();
    }

    public String displayName() {
        if (providerName != null && !providerName.isBlank()) {
            return providerName.trim();
        }
        if (baseUrl != null && !baseUrl.isBlank()) {
            try {
                String host = URI.create(baseUrl.trim()).getHost();
                if (host != null && !host.isBlank()) {
                    return host;
                }
            } catch (Exception ignored) {
            }
        }
        return "byok";
    }

    public String formatModeLabel() {
        String trimmedModel = model == null ? "" : model.trim();
        if (providerName != null && !providerName.isBlank()) {
            return "byok(" + providerName.trim() + "/" + trimmedModel + ")";
        }
        return "byok(" + trimmedModel + ")";
    }

    @Override
    public String toString() {
        return "LlmOverride[provider=" + displayName() + ", baseUrl=" + baseUrl + ", model=" + model + ", apiKey=***]";
    }
}
