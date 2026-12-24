package com.opspilot.core.guardrail;

import com.opspilot.common.model.ToolExecutionResult;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory lock and idempotency store used in local/test mode when Redis is excluded.
 */
@Component
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryIdempotencyAndLockService implements IdempotencyAndLockService {

    private final ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedResult> idempotencyCache = new ConcurrentHashMap<>();

    @Override
    public boolean tryAcquireLock(String lockKey, String ownerToken, Duration ttl) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        boolean[] acquired = {false};
        locks.compute(lockKey, (k, existing) -> {
            if (existing == null || existing.expiresAt().isBefore(now)) {
                acquired[0] = true;
                return new LockEntry(ownerToken, expiresAt);
            }
            return existing;
        });
        return acquired[0];
    }

    @Override
    public boolean renewLock(String lockKey, String ownerToken, Duration ttl) {
        Instant newExpiry = Instant.now().plus(ttl);
        boolean[] renewed = {false};
        locks.computeIfPresent(lockKey, (k, existing) -> {
            if (existing.ownerToken().equals(ownerToken)) {
                renewed[0] = true;
                return new LockEntry(ownerToken, newExpiry);
            }
            return existing;
        });
        return renewed[0];
    }

    @Override
    public void releaseLock(String lockKey, String ownerToken) {
        locks.computeIfPresent(lockKey, (k, existing) ->
                existing.ownerToken().equals(ownerToken) ? null : existing);
    }

    @Override
    public Optional<ToolExecutionResult> getCachedIdempotentResult(String idempotencyKey) {
        CachedResult cached = idempotencyCache.get(idempotencyKey);
        if (cached == null) {
            return Optional.empty();
        }
        if (cached.expiresAt().isBefore(Instant.now())) {
            idempotencyCache.remove(idempotencyKey);
            return Optional.empty();
        }
        return Optional.of(cached.result());
    }

    @Override
    public void storeIdempotentResult(String idempotencyKey, ToolExecutionResult result, Duration ttl) {
        idempotencyCache.put(idempotencyKey, new CachedResult(result, Instant.now().plus(ttl)));
    }

    @Override
    public String backendMode() {
        return "in-memory";
    }

    private record LockEntry(String ownerToken, Instant expiresAt) {
    }

    private record CachedResult(ToolExecutionResult result, Instant expiresAt) {
    }
}
