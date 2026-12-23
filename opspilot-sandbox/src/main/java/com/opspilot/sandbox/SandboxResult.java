package com.opspilot.sandbox;

/**
 * Result returned from a sandbox execution.
 */
public record SandboxResult(
        boolean success,
        int exitCode,
        String stdout,
        String stderr,
        long latencyMs,
        String executorType
) {
}
