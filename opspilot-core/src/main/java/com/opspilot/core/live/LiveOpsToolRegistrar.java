package com.opspilot.core.live;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.mcp.tool.OpsTool;
import com.opspilot.mcp.tool.OpsToolRegistry;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Overrides core ops tools with 100% REAL live adapters when opspilot.telemetry.mode=live:
 * - PostgreSQL: pg_stat_activity, pg_locks, pg_indexes, read-only EXPLAIN, pg_terminate_backend (HITL)
 * - Redis: INFO memory/clients/stats, SLOWLOG GET 10, bounded SCAN hotkeys, protected DEL (HITL)
 * - JVM: ManagementFactory GC / Heap / Thread / Deadlock MXBeans + HikariPoolMXBean
 * - Docker: docker ps / docker logs --tail
 * - Git: git log / git show --stat
 */
@Component
@ConditionalOnProperty(name = "opspilot.telemetry.mode", havingValue = "live")
public class LiveOpsToolRegistrar {

    private static final Logger log = LoggerFactory.getLogger(LiveOpsToolRegistrar.class);
    private static final Pattern FORBIDDEN_SQL_PATTERN = Pattern.compile(
            "\\b(insert|update|delete|drop|alter|truncate|create|grant|revoke|copy|pg_terminate_backend|pg_cancel_backend)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final List<String> PROTECTED_REDIS_PREFIXES = List.of(
            "opspilot:stream:", "opspilot:seq:", "opspilot:lock:", "opspilot:idemp:"
    );

    private final OpsToolRegistry toolRegistry;
    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final OpsTargetProperties targetProperties;
    private final ThreadPoolChaosTargetService threadPoolTarget;

    public LiveOpsToolRegistrar(
            OpsToolRegistry toolRegistry,
            DataSource dataSource,
            JdbcTemplate jdbcTemplate,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            OpsTargetProperties targetProperties,
            ThreadPoolChaosTargetService threadPoolTarget
    ) {
        this.toolRegistry = toolRegistry;
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplateProvider = redisTemplateProvider;
        this.targetProperties = targetProperties;
        this.threadPoolTarget = threadPoolTarget;
    }

    @PostConstruct
    public void registerLiveAdapters() {
        registerPostgresTools();
        registerRedisTools();
        registerJvmAndMetricsTools();
        registerDockerAndGitTools();
        log.info("Registered REAL live telemetry adapters (PG/Redis/JVM/Docker/Git) into OpsToolRegistry (total={})",
                toolRegistry.size());
    }

    private void registerPostgresTools() {
        override("query_slow_sql", (id, args) -> {
            long t0 = System.currentTimeMillis();
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                        SELECT pid, usename, datname, state, wait_event_type, wait_event,
                               ROUND(EXTRACT(EPOCH FROM (NOW() - query_start))::numeric, 2) AS duration_sec,
                               LEFT(query, 300) AS query
                        FROM pg_stat_activity
                        WHERE pid <> pg_backend_pid()
                          AND state IS NOT NULL
                          AND state <> 'idle'
                        ORDER BY duration_sec DESC NULLS LAST
                        LIMIT 15
                        """);
                String summary = rows.isEmpty()
                        ? "PostgreSQL 当前无活跃慢查询"
                        : "从 pg_stat_activity 捕获 " + rows.size() + " 条活跃 SQL（最长 " + rows.get(0).get("duration_sec") + "s，pid=" + rows.get(0).get("pid") + "）";
                return ToolExecutionResult.ok(id, "query_slow_sql", summary,
                        Map.of("source", "postgresql:pg_stat_activity", "activeQueries", rows), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_slow_sql", "PG 查询失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("query_db_lock_waits", (id, args) -> {
            long t0 = System.currentTimeMillis();
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                        SELECT l.pid, a.usename, a.datname, l.locktype, l.mode, l.granted,
                               LEFT(a.query, 240) AS query
                        FROM pg_locks l
                        JOIN pg_stat_activity a ON a.pid = l.pid
                        WHERE NOT l.granted
                        LIMIT 20
                        """);
                return ToolExecutionResult.ok(id, "query_db_lock_waits",
                        rows.isEmpty() ? "PostgreSQL 当前无未授予锁等待" : "发现 " + rows.size() + " 条锁等待记录",
                        Map.of("source", "postgresql:pg_locks", "lockWaits", rows), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_db_lock_waits", "锁等待查询失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("query_db_connection_pool", (id, args) -> {
            long t0 = System.currentTimeMillis();
            try {
                List<Map<String, Object>> counts = jdbcTemplate.queryForList(
                        "SELECT COALESCE(state, 'background') AS state, COUNT(*) AS cnt FROM pg_stat_activity GROUP BY state");
                String maxConn = jdbcTemplate.queryForObject("SHOW max_connections", String.class);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("source", "postgresql+hikari");
                data.put("maxConnections", maxConn);
                data.put("sessionsByState", counts);
                if (dataSource instanceof HikariDataSource hds && hds.getHikariPoolMXBean() != null) {
                    HikariPoolMXBean mx = hds.getHikariPoolMXBean();
                    data.put("hikariActive", mx.getActiveConnections());
                    data.put("hikariIdle", mx.getIdleConnections());
                    data.put("hikariTotal", mx.getTotalConnections());
                    data.put("hikariAwaiting", mx.getThreadsAwaitingConnection());
                }
                return ToolExecutionResult.ok(id, "query_db_connection_pool",
                        "已读取 PostgreSQL 连接分布与 HikariCP 实时连接池状态", data, ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_db_connection_pool", "连接池查询失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("query_table_indexes", (id, args) -> {
            long t0 = System.currentTimeMillis();
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = 'public' ORDER BY tablename, indexname LIMIT 40");
                return ToolExecutionResult.ok(id, "query_table_indexes",
                        "查询到 " + rows.size() + " 条真实索引定义",
                        Map.of("source", "postgresql:pg_indexes", "indexes", rows), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_table_indexes", "索引查询失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("explain_sql_plan", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String sql = String.valueOf(args.getOrDefault("sql", ""));
            String check = validateReadOnlySelect(sql);
            if (check != null) {
                return ToolExecutionResult.fail(id, "explain_sql_plan", check, ms(t0));
            }
            try {
                List<String> planLines = jdbcTemplate.queryForList("EXPLAIN (FORMAT TEXT) " + sql.trim(), String.class);
                return ToolExecutionResult.ok(id, "explain_sql_plan",
                        "已执行真实 EXPLAIN 执行计划（" + planLines.size() + " 行）",
                        Map.of("source", "postgresql:explain", "plan", planLines), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "explain_sql_plan", "EXPLAIN 执行失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("kill_slow_query", (id, args) -> {
            long t0 = System.currentTimeMillis();
            int pid;
            try {
                pid = Integer.parseInt(String.valueOf(args.get("queryThreadId")).trim());
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "kill_slow_query", "无效的整数 PID: " + args.get("queryThreadId"), ms(t0));
            }
            try {
                Integer myPid = jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
                if (myPid != null && myPid == pid) {
                    return ToolExecutionResult.fail(id, "kill_slow_query", "安全护栏：禁止终止当前 OpsPilot 后端连接 PID=" + pid, ms(t0));
                }
                List<Map<String, Object>> exists = jdbcTemplate.queryForList(
                        "SELECT pid, state, LEFT(query, 200) AS query FROM pg_stat_activity WHERE pid = ?", pid);
                if (exists.isEmpty()) {
                    return ToolExecutionResult.ok(id, "kill_slow_query",
                            "目标 PID=" + pid + " 已不在活跃会话中（可能已执行结束）",
                            Map.of("pid", pid, "terminated", false, "reason", "not_found"), ms(t0));
                }
                Boolean terminated = jdbcTemplate.queryForObject("SELECT pg_terminate_backend(?)", Boolean.class, pid);
                return ToolExecutionResult.ok(id, "kill_slow_query",
                        "已真实执行 pg_terminate_backend(" + pid + ") => " + terminated,
                        Map.of("source", "postgresql", "pid", pid, "terminated", Boolean.TRUE.equals(terminated),
                                "targetQuery", exists.get(0).get("query")), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "kill_slow_query", "终止慢查询失败: " + ex.getMessage(), ms(t0));
            }
        });
    }

    private void registerRedisTools() {
        override("query_redis_memory_stats", (id, args) -> {
            long t0 = System.currentTimeMillis();
            StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
            if (rt == null) {
                return ToolExecutionResult.fail(id, "query_redis_memory_stats", "当前未启用 Redis 连接", ms(t0));
            }
            try {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("source", "redis:INFO");
                Properties mem = rt.execute((RedisConnection c) -> c.serverCommands().info("memory"));
                Properties clients = rt.execute((RedisConnection c) -> c.serverCommands().info("clients"));
                Properties stats = rt.execute((RedisConnection c) -> c.serverCommands().info("stats"));
                if (mem != null) {
                    info.put("usedMemoryHuman", mem.getProperty("used_memory_human"));
                    info.put("usedMemoryPeakHuman", mem.getProperty("used_memory_peak_human"));
                    info.put("memFragmentationRatio", mem.getProperty("mem_fragmentation_ratio"));
                }
                if (clients != null) {
                    info.put("connectedClients", clients.getProperty("connected_clients"));
                }
                if (stats != null) {
                    info.put("keyspaceHits", stats.getProperty("keyspace_hits"));
                    info.put("keyspaceMisses", stats.getProperty("keyspace_misses"));
                    info.put("evictedKeys", stats.getProperty("evicted_keys"));
                    info.put("instantaneousOpsPerSec", stats.getProperty("instantaneous_ops_per_sec"));
                }
                return ToolExecutionResult.ok(id, "query_redis_memory_stats",
                        "Redis 内存=" + info.get("usedMemoryHuman") + "，连接数=" + info.get("connectedClients"), info, ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_redis_memory_stats", "Redis INFO 失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("query_redis_slowlog", (id, args) -> {
            long t0 = System.currentTimeMillis();
            StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
            if (rt == null) {
                return ToolExecutionResult.fail(id, "query_redis_slowlog", "当前未启用 Redis 连接", ms(t0));
            }
            try {
                Object raw = rt.execute((RedisConnection c) ->
                        c.execute("SLOWLOG", "GET".getBytes(StandardCharsets.UTF_8), "10".getBytes(StandardCharsets.UTF_8)));
                Object decoded = raw == null ? List.of() : decodeRedisValue(raw);
                int count = (decoded instanceof List<?> list) ? list.size() : 0;
                return ToolExecutionResult.ok(id, "query_redis_slowlog",
                        "已查询真实 Redis SLOWLOG GET 10（命中 " + count + " 条慢命令）",
                        Map.of("source", "redis:SLOWLOG", "count", count, "entries", decoded), ms(t0));
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                return ToolExecutionResult.fail(id, "query_redis_slowlog", "Redis SLOWLOG 失败: " + msg, ms(t0));
            }
        });

        override("query_redis_hotkeys", (id, args) -> {
            long t0 = System.currentTimeMillis();
            StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
            if (rt == null) {
                return ToolExecutionResult.fail(id, "query_redis_hotkeys", "当前未启用 Redis 连接", ms(t0));
            }
            try {
                List<Map<String, Object>> sampled = new ArrayList<>();
                rt.execute((RedisConnection c) -> {
                    ScanOptions opts = ScanOptions.scanOptions().count(100).build();
                    try (Cursor<byte[]> cursor = c.keyCommands().scan(opts)) {
                        int limit = 50;
                        while (cursor.hasNext() && sampled.size() < limit) {
                            byte[] keyBytes = cursor.next();
                            String key = new String(keyBytes, StandardCharsets.UTF_8);
                            Long ttl = c.keyCommands().ttl(keyBytes);
                            String type = String.valueOf(c.keyCommands().type(keyBytes));
                            long sizeBytes = 0L;
                            if ("STRING".equalsIgnoreCase(type)) {
                                Long len = c.stringCommands().strLen(keyBytes);
                                sizeBytes = len == null ? 0L : len;
                            }
                            sampled.add(Map.of("key", key, "type", type, "ttlSec", ttl == null ? -1 : ttl, "stringBytes", sizeBytes));
                        }
                    }
                    return null;
                });
                sampled.sort((a, b) -> Long.compare(((Number) b.get("stringBytes")).longValue(), ((Number) a.get("stringBytes")).longValue()));
                List<Map<String, Object>> top = sampled.subList(0, Math.min(15, sampled.size()));
                return ToolExecutionResult.ok(id, "query_redis_hotkeys",
                        "已通过 SCAN 采样 " + sampled.size() + " 个真实 Redis key（Top-" + top.size() + " 按体积排序）",
                        Map.of("source", "redis:SCAN", "keys", top), ms(t0));
            } catch (Exception ex) {
                return ToolExecutionResult.fail(id, "query_redis_hotkeys", "Redis SCAN 失败: " + ex.getMessage(), ms(t0));
            }
        });

        override("evict_cache_key", (id, args) -> {
            long t0 = System.currentTimeMillis();
            StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
            if (rt == null) {
                return ToolExecutionResult.fail(id, "evict_cache_key", "当前未启用 Redis 连接", ms(t0));
            }
            String key = String.valueOf(args.getOrDefault("cacheKey", "")).trim();
            if (key.isEmpty()) {
                return ToolExecutionResult.fail(id, "evict_cache_key", "cacheKey 不能为空", ms(t0));
            }
            for (String prefix : PROTECTED_REDIS_PREFIXES) {
                if (key.startsWith(prefix)) {
                    return ToolExecutionResult.fail(id, "evict_cache_key",
                            "安全护栏：禁止删除 OpsPilot 系统键 prefix=" + prefix, ms(t0));
                }
            }
            Boolean deleted = rt.delete(key);
            return ToolExecutionResult.ok(id, "evict_cache_key",
                    "已真实执行 Redis DEL " + key + " => " + deleted,
                    Map.of("source", "redis:DEL", "cacheKey", key, "deleted", Boolean.TRUE.equals(deleted)), ms(t0));
        });
    }

    private void registerJvmAndMetricsTools() {
        override("query_metrics", (id, args) -> {
            long t0 = System.currentTimeMillis();
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            ThreadMXBean thr = ManagementFactory.getThreadMXBean();
            long heapUsedMb = mem.getHeapMemoryUsage().getUsed() / (1024 * 1024);
            long heapMaxMb = Math.max(1, mem.getHeapMemoryUsage().getMax() / (1024 * 1024));

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("source", "live:jvm+pg+redis");
            data.put("jvmHeapUsedMb", heapUsedMb);
            data.put("jvmHeapMaxMb", heapMaxMb);
            data.put("jvmHeapUsedPct", Math.round((heapUsedMb * 1000.0) / heapMaxMb) / 10.0);
            data.put("jvmLiveThreads", thr.getThreadCount());
            Map<String, Object> workerSnap = threadPoolTarget.snapshot();
            data.put("workerPoolActive", workerSnap.get("activeCount"));
            data.put("workerPoolQueueSize", workerSnap.get("queueSize"));
            data.put("workerPoolRejected", workerSnap.get("rejectedCount"));
            data.put("workerPoolSaturated", workerSnap.get("saturated"));
            try {
                Integer activeSql = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND state = 'active'",
                        Integer.class);
                data.put("pgActiveQueries", activeSql);
            } catch (Exception ex) {
                data.put("pgError", ex.getMessage());
            }
            return ToolExecutionResult.ok(id, "query_metrics",
                    "实时指标：JVM 堆 " + data.get("jvmHeapUsedPct") + "%，线程 " + thr.getThreadCount()
                            + "，PG 活跃查询 " + data.getOrDefault("pgActiveQueries", "?")
                            + "，业务线程池 " + workerSnap.get("activeCount") + "/" + workerSnap.get("maxPoolSize")
                            + " (队列 " + workerSnap.get("queueSize") + "/" + workerSnap.get("queueCapacity") + ")",
                    data, ms(t0));
        });

        override("query_jvm_gc_stats", (id, args) -> {
            long t0 = System.currentTimeMillis();
            List<Map<String, Object>> gcs = new ArrayList<>();
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                gcs.add(Map.of("name", gc.getName(), "count", gc.getCollectionCount(), "timeMs", gc.getCollectionTime()));
            }
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            return ToolExecutionResult.ok(id, "query_jvm_gc_stats",
                    "已读取真实 JVM GC 统计（" + gcs.size() + " 个收集器）",
                    Map.of("source", "jvm:ManagementFactory",
                            "collectors", gcs,
                            "heapUsedMb", mem.getHeapMemoryUsage().getUsed() / (1024 * 1024),
                            "nonHeapUsedMb", mem.getNonHeapMemoryUsage().getUsed() / (1024 * 1024)), ms(t0));
        });

        override("query_thread_pool_stats", (id, args) -> {
            long t0 = System.currentTimeMillis();
            ThreadMXBean thr = ManagementFactory.getThreadMXBean();
            long[] deadlocked = thr.findDeadlockedThreads();
            Map<String, Object> worker = threadPoolTarget.snapshot();
            boolean saturated = Boolean.TRUE.equals(worker.get("saturated"));
            String summary = saturated
                    ? "告警：order-worker 业务线程池已饱和！活跃=" + worker.get("activeCount") + "/" + worker.get("maxPoolSize")
                            + "，队列积压=" + worker.get("queueSize") + "/" + worker.get("queueCapacity")
                            + "，累计拒绝=" + worker.get("rejectedCount")
                    : "JVM 线程=" + thr.getThreadCount() + "，峰值=" + thr.getPeakThreadCount()
                            + "，死锁=" + (deadlocked == null ? 0 : deadlocked.length)
                            + "；order-worker=" + worker.get("activeCount") + "/" + worker.get("maxPoolSize")
                            + " (队列 " + worker.get("queueSize") + ")";
            return ToolExecutionResult.ok(id, "query_thread_pool_stats",
                    summary,
                    Map.of("source", "jvm:ThreadMXBean+ThreadPoolExecutor",
                            "threadCount", thr.getThreadCount(),
                            "peakThreadCount", thr.getPeakThreadCount(),
                            "daemonThreadCount", thr.getDaemonThreadCount(),
                            "deadlockedCount", deadlocked == null ? 0 : deadlocked.length,
                            "businessWorkerPool", worker), ms(t0));
        });

        override("toggle_circuit_breaker", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String state = String.valueOf(args.getOrDefault("state", "OPEN")).trim().toUpperCase(Locale.ROOT);
            Map<String, Object> res = threadPoolTarget.applyCircuitBreaker(state);
            if (res.containsKey("error")) {
                return ToolExecutionResult.fail(id, "toggle_circuit_breaker", String.valueOf(res.get("error")), ms(t0));
            }
            String summary = "已真实切换 order-worker 下游熔断开关为 " + res.get("circuitState")
                    + "（取消/排空阻塞任务 " + res.get("cancelledTasks") + " 个）";
            return ToolExecutionResult.ok(id, "toggle_circuit_breaker", summary, res, ms(t0));
        });
    }

    private void registerDockerAndGitTools() {
        override("list_k8s_pods", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String output = execReadCmd(List.of("docker", "ps", "--format", "{{.Names}}|{{.Image}}|{{.Status}}|{{.Ports}}"), 8);
            List<String> containers = Arrays.stream(output.split("\\R")).filter(l -> !l.isBlank()).toList();
            return ToolExecutionResult.ok(id, "list_k8s_pods",
                    "本机正在运行 " + containers.size() + " 个 Docker 容器",
                    Map.of("source", "docker:ps", "containers", containers), ms(t0));
        });

        override("query_error_logs", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String reqService = String.valueOf(args.getOrDefault("service", "postgres")).toLowerCase(Locale.ROOT);
            String container = targetProperties.getMonitoredContainers().stream()
                    .filter(c -> reqService.contains(c.toLowerCase(Locale.ROOT)))
                    .findFirst()
                    .orElse("postgres");
            String raw = execReadCmd(List.of("docker", "logs", "--tail", "60", container), 8);
            List<String> errors = Arrays.stream(raw.split("\\R"))
                    .filter(l -> l.toUpperCase(Locale.ROOT).contains("ERROR")
                            || l.toUpperCase(Locale.ROOT).contains("WARN")
                            || l.toUpperCase(Locale.ROOT).contains("FATAL"))
                    .toList();
            return ToolExecutionResult.ok(id, "query_error_logs",
                    "读取容器 [" + container + "] 最近 60 行日志，命中 " + errors.size() + " 条 ERROR/WARN",
                    Map.of("source", "docker:logs:" + container, "errorLines", errors,
                            "tailSample", Arrays.stream(raw.split("\\R")).limit(15).toList()), ms(t0));
        });

        override("list_deployments", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String output = execReadCmd(List.of(
                    "git", "-C", targetProperties.getGitRepoPath(),
                    "log", "-n", "8", "--pretty=format:%h|%an|%ad|%s", "--date=short"), 8);
            List<String> commits = Arrays.stream(output.split("\\R")).filter(l -> !l.isBlank()).toList();
            return ToolExecutionResult.ok(id, "list_deployments",
                    "已读取最近 " + commits.size() + " 条真实 Git 提交发布记录",
                    Map.of("source", "git:log", "repo", targetProperties.getGitRepoPath(), "commits", commits), ms(t0));
        });

        override("diff_release_commits", (id, args) -> {
            long t0 = System.currentTimeMillis();
            String output = execReadCmd(List.of(
                    "git", "-C", targetProperties.getGitRepoPath(),
                    "show", "--stat", "--oneline", "HEAD"), 8);
            return ToolExecutionResult.ok(id, "diff_release_commits",
                    "已获取 HEAD 最近一次真实变更统计",
                    Map.of("source", "git:show", "stat", output), ms(t0));
        });
    }

    public static String validateReadOnlySelect(String sql) {
        if (sql == null || sql.isBlank()) {
            return "SQL 不能为空";
        }
        String trimmed = sql.trim();
        if (!trimmed.toUpperCase(Locale.ROOT).startsWith("SELECT")) {
            return "安全护栏：explain_sql_plan 仅允许只读 SELECT 语句";
        }
        if (trimmed.contains(";")) {
            return "安全护栏：禁止包含分号多语句";
        }
        if (FORBIDDEN_SQL_PATTERN.matcher(trimmed).find()) {
            return "安全护栏：检测到非只读 SQL 关键词，已拒绝执行";
        }
        return null;
    }

    private void override(String name, BiFunction<String, Map<String, Object>, ToolExecutionResult> handler) {
        toolRegistry.findByName(name).ifPresent(existing -> {
            ToolDescriptor desc = existing.descriptor();
            // Add explicit sql parameter descriptor for explain_sql_plan in live mode
            if ("explain_sql_plan".equals(name)) {
                desc = new ToolDescriptor(desc.name(), desc.category(), desc.description(),
                        ToolRiskLevel.READ_ONLY, Map.of("sql", "string"), desc.tags());
            }
            final ToolDescriptor finalDesc = desc;
            toolRegistry.register(new OpsTool() {
                @Override
                public ToolDescriptor descriptor() {
                    return finalDesc;
                }

                @Override
                public ToolExecutionResult execute(String callId, Map<String, Object> arguments) {
                    return handler.apply(callId, arguments == null ? Map.of() : arguments);
                }
            });
        });
    }

    private String execReadCmd(List<String> cmd, long timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) != -1 && out.size() < 16384) {
                        out.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            });
            boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "[timeout after " + timeoutSec + "s]";
            }
            reader.join(1500);
            return out.toString(StandardCharsets.UTF_8).trim();
        } catch (Exception ex) {
            return "[cmd error: " + ex.getMessage() + "]";
        }
    }

    private Object decodeRedisValue(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        if (val instanceof List<?> list) {
            List<Object> decodedList = new ArrayList<>(list.size());
            for (Object item : list) {
                decodedList.add(decodeRedisValue(item));
            }
            return decodedList;
        }
        return val;
    }

    private long ms(long start) {
        return Math.max(0L, System.currentTimeMillis() - start);
    }
}
