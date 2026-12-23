package com.opspilot.sandbox;

import java.util.Map;

/**
 * Contract for isolated diagnostic script execution (Local mock or Docker warm pool).
 */
public interface SandboxExecutor {
    SandboxResult execute(SandboxRequest request);

    String mode();

    Map<String, Object> stats();
}
