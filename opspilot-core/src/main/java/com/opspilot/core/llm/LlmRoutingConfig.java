package com.opspilot.core.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-request transient routing configuration for single-provider or multi-site aggregation failover.
 * SECURITY: Never persisted to DB, checkpoints, Redis, or logs.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LlmRoutingConfig(
        String routingMode,
        List<LlmOverride> endpoints
) {
    public static LlmRoutingConfig single(LlmOverride endpoint) {
        if (endpoint == null) {
            return new LlmRoutingConfig("single", List.of());
        }
        return new LlmRoutingConfig("single", List.of(endpoint));
    }

    public List<LlmOverride> validEndpoints() {
        if (endpoints == null || endpoints.isEmpty()) {
            return List.of();
        }
        List<LlmOverride> valid = new ArrayList<>();
        for (LlmOverride ep : endpoints) {
            if (ep != null && ep.isValid()) {
                valid.add(ep);
            }
        }
        return List.copyOf(valid);
    }

    public boolean isValid() {
        return !validEndpoints().isEmpty();
    }

    public boolean isAggregate() {
        return "aggregate-failover".equalsIgnoreCase(routingMode) || validEndpoints().size() > 1;
    }

    public String formatModeLabel(String defaultMode) {
        List<LlmOverride> valid = validEndpoints();
        if (valid.isEmpty()) {
            return defaultMode;
        }
        if (valid.size() > 1 || "aggregate-failover".equalsIgnoreCase(routingMode)) {
            return "aggregate(" + valid.size() + " endpoints)";
        }
        return valid.get(0).formatModeLabel();
    }

    @Override
    public String toString() {
        List<LlmOverride> valid = validEndpoints();
        return "LlmRoutingConfig[mode=" + routingMode + ", endpoints=" + valid + "]";
    }
}
