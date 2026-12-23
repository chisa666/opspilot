package com.opspilot.sandbox;

import java.util.Map;

/**
 * Request to execute an isolated diagnostic script inside a sandbox.
 */
public record SandboxRequest(
        String runId,
        String language,
        String script,
        long timeoutSeconds,
        Map<String, String> env
) {
    public SandboxRequest {
        timeoutSeconds = timeoutSeconds <= 0 ? 15 : timeoutSeconds;
        env = env == null ? Map.of() : Map.copyOf(env);
    }
}
