package com.opspilot.core.live;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Controlled live chaos-engineering helpers for realistic SRE drills against local PostgreSQL & Redis.
 */
@Service
public class ChaosLabService {

    private static final Logger log = LoggerFactory.getLogger(ChaosLabService.class);

    private final DataSource dataSource;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ThreadPoolChaosTargetService threadPoolTarget;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ChaosLabService(
            DataSource dataSource,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ThreadPoolChaosTargetService threadPoolTarget
    ) {
        this.dataSource = dataSource;
        this.redisTemplateProvider = redisTemplateProvider;
        this.threadPoolTarget = threadPoolTarget;
    }

    public Map<String, Object> injectPgSlowQuery(int requestedSeconds) {
        int seconds = Math.max(5, Math.min(requestedSeconds <= 0 ? 45 : requestedSeconds, 120));
        try (Connection probe = dataSource.getConnection()) {
            String product = probe.getMetaData().getDatabaseProductName();
            if (product == null || !product.toLowerCase().contains("postgresql")) {
                return Map.of("injected", false, "reason", "当前为非 PostgreSQL 数据源（" + product + "），请使用 docker profile 启动。");
            }
        } catch (Exception ex) {
            return Map.of("injected", false, "reason", "数据库连接失败: " + ex.getMessage());
        }

        CompletableFuture<Integer> pidFuture = new CompletableFuture<>();
        executor.submit(() -> {
            try (Connection conn = dataSource.getConnection()) {
                int pid;
                try (PreparedStatement ps = conn.prepareStatement("SELECT pg_backend_pid()");
                     ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    pid = rs.getInt(1);
                }
                pidFuture.complete(pid);
                log.info("ChaosLab injected real PG slow query: pid={}, duration={}s", pid, seconds);
                try (PreparedStatement sleep = conn.prepareStatement("SELECT /* opspilot-chaos-slow-query */ pg_sleep(?)")) {
                    sleep.setInt(1, seconds);
                    sleep.execute();
                }
                log.info("ChaosLab PG slow query finished normally: pid={}", pid);
            } catch (Exception ex) {
                if (!pidFuture.isDone()) {
                    pidFuture.completeExceptionally(ex);
                } else {
                    log.info("ChaosLab PG slow query interrupted/terminated as expected: {}", ex.getMessage());
                }
            }
        });

        try {
            int pid = pidFuture.get(5, TimeUnit.SECONDS);
            return Map.of(
                    "injected", true,
                    "target", "postgresql",
                    "pid", pid,
                    "durationSeconds", seconds,
                    "sql", "SELECT /* opspilot-chaos-slow-query */ pg_sleep(" + seconds + ")"
            );
        } catch (Exception ex) {
            return Map.of("injected", false, "reason", "注入慢查询超时或失败: " + ex.getMessage());
        }
    }

    public Map<String, Object> injectRedisBigKeys(int requestedCount, int requestedSizeKb) {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        if (rt == null) {
            return Map.of("injected", false, "reason", "当前未启用 Redis 连接，请使用 docker profile 启动。");
        }
        int count = Math.max(1, Math.min(requestedCount <= 0 ? 5 : requestedCount, 30));
        int sizeKb = Math.max(1, Math.min(requestedSizeKb <= 0 ? 32 : requestedSizeKb, 128));
        String payload = "x".repeat(sizeKb * 1024);
        Duration ttl = Duration.ofSeconds(180);

        List<String> createdKeys = new ArrayList<>();
        String hotkey = "demo:hotkey:sku_10086";
        rt.opsForValue().set(hotkey, payload, ttl);
        createdKeys.add(hotkey);

        for (int i = 1; i < count; i++) {
            String key = "demo:bigkey:item_" + i;
            rt.opsForValue().set(key, payload, ttl);
            createdKeys.add(key);
        }

        return Map.of(
                "injected", true,
                "target", "redis",
                "keyCount", createdKeys.size(),
                "valueSizeKb", sizeKb,
                "ttlSeconds", 180,
                "keys", createdKeys
        );
    }

    public Map<String, Object> injectThreadPoolExhaustion(int taskCount, int holdSeconds) {
        return threadPoolTarget.injectSaturation(taskCount, holdSeconds);
    }

    public Map<String, Object> verifyRecovery(String target, Map<String, Object> params) {
        String safeTarget = target == null ? "" : target.trim().toLowerCase();
        Map<String, Object> safeParams = params == null ? Map.of() : params;
        if ("thread-pool".equals(safeTarget)) {
            return threadPoolTarget.verifyRecoveryProbe();
        }
        if ("pg-slow-query".equals(safeTarget)) {
            return verifyPgSlowQueryRecovery(safeParams);
        }
        if ("redis-big-keys".equals(safeTarget)) {
            return verifyRedisBigKeyRecovery(safeParams);
        }
        return Map.of("target", safeTarget, "recovered", false, "reason", "未知恢复目标，支持: pg-slow-query / redis-big-keys / thread-pool");
    }

    private Map<String, Object> verifyPgSlowQueryRecovery(Map<String, Object> params) {
        try (Connection conn = dataSource.getConnection()) {
            Object rawPid = params.get("pid");
            int activeCount;
            if (rawPid != null && !String.valueOf(rawPid).isBlank()) {
                int pid = Integer.parseInt(String.valueOf(rawPid).trim());
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM pg_stat_activity WHERE pid = ? AND state = 'active'")) {
                    ps.setInt(1, pid);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        activeCount = rs.getInt(1);
                    }
                }
                return Map.of("target", "pg-slow-query", "pid", pid,
                        "activeSlowQueries", activeCount, "recovered", activeCount == 0);
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND state = 'active' AND query LIKE '%opspilot-chaos-slow-query%'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                activeCount = rs.getInt(1);
            }
            return Map.of("target", "pg-slow-query",
                    "activeSlowQueries", activeCount, "recovered", activeCount == 0);
        } catch (Exception ex) {
            return Map.of("target", "pg-slow-query", "recovered", false, "error", ex.getMessage());
        }
    }

    private Map<String, Object> verifyRedisBigKeyRecovery(Map<String, Object> params) {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        if (rt == null) {
            return Map.of("target", "redis-big-keys", "recovered", false, "reason", "Redis 未启用");
        }
        String cacheKey = String.valueOf(params.getOrDefault("cacheKey", "demo:hotkey:sku_10086")).trim();
        Boolean exists = rt.hasKey(cacheKey);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("target", "redis-big-keys");
        result.put("cacheKey", cacheKey);
        result.put("exists", Boolean.TRUE.equals(exists));
        result.put("recovered", Boolean.FALSE.equals(exists));
        try {
            Properties mem = rt.execute((org.springframework.data.redis.connection.RedisConnection c) ->
                    c.serverCommands().info("memory"));
            if (mem != null) {
                result.put("usedMemoryHuman", mem.getProperty("used_memory_human"));
            }
        } catch (Exception ignored) {
        }
        return result;
    }
}
