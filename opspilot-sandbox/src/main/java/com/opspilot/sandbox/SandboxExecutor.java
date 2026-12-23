package com.opspilot.sandbox;

/**
 * Contract for isolated diagnostic script execution (Local mock or Docker warm pool).
 */
public interface SandboxExecutor {
    SandboxResult execute(SandboxRequest request);

    String mode();
}
