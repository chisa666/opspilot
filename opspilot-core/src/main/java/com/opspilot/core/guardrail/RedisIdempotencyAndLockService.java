package com.opspilot.core.guardrail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ToolExecutionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Production Redis-backed distributed lock (SET NX EX + Lua atomic compare-and-delete)
 * and JSON idempotency cache protecting high-risk write ops across instances.
 */
@Component
@Primary
@ConditionalOnProperty(name = "opspilot.redis.enabled", havingValue = "true")
public class RedisIdempotencyAndLockService implements IdempotencyAndLockService {

    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyAndLockService.class);
    private static final String LOCK_PREFIX = "opspilot:lock:";
    private static final String IDEMP_PREFIX = "opspilot:idemp:";

    private static final DefaultRedisScript<Long> RENEW_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class
    );

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisIdempotencyAndLockService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean tryAcquireLock(String lockKey, String ownerToken, Duration ttl) {
        Boolean ok = redisTemplate.opsForValue().setIfAbsent(LOCK_PREFIX + lockKey, ownerToken, ttl);
        return Boolean.TRUE.equals(ok);
    }

    @Override
    public boolean renewLock(String lockKey, String ownerToken, Duration ttl) {
        Long ok = redisTemplate.execute(
                RENEW_LOCK_SCRIPT,
                List.of(LOCK_PREFIX + lockKey),
                ownerToken,
                String.valueOf(Math.max(1000L, ttl.toMillis()))
        );
        return Long.valueOf(1L).equals(ok);
    }

    @Override
    public void releaseLock(String lockKey, String ownerToken) {
        redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(LOCK_PREFIX + lockKey), ownerToken);
    }

    @Override
    public Optional<ToolExecutionResult> getCachedIdempotentResult(String idempotencyKey) {
        String json = redisTemplate.opsForValue().get(IDEMP_PREFIX + idempotencyKey);
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(json, ToolExecutionResult.class));
        } catch (Exception ex) {
            log.warn("Failed to deserialize cached idempotent result for key={}", idempotencyKey, ex);
            return Optional.empty();
        }
    }

    @Override
    public void storeIdempotentResult(String idempotencyKey, ToolExecutionResult result, Duration ttl) {
        try {
            String json = objectMapper.writeValueAsString(result);
            redisTemplate.opsForValue().set(IDEMP_PREFIX + idempotencyKey, json, ttl);
        } catch (Exception ex) {
            log.warn("Failed to cache idempotent result for key={}", idempotencyKey, ex);
        }
    }

    @Override
    public String backendMode() {
        return "redis";
    }
}
