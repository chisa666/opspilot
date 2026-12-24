package com.opspilot.core.guardrail;

import com.opspilot.common.model.ToolExecutionResult;

import java.time.Duration;
import java.util.Optional;

/**
 * Distributed lock and idempotency result store protecting high-risk write tools from duplicate execution.
 */
public interface IdempotencyAndLockService {

    boolean tryAcquireLock(String lockKey, String ownerToken, Duration ttl);

    boolean renewLock(String lockKey, String ownerToken, Duration ttl);

    void releaseLock(String lockKey, String ownerToken);

    Optional<ToolExecutionResult> getCachedIdempotentResult(String idempotencyKey);

    void storeIdempotentResult(String idempotencyKey, ToolExecutionResult result, Duration ttl);

    String backendMode();
}
