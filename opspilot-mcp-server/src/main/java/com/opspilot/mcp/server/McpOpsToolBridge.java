package com.opspilot.mcp.server;

import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Exposes all 15 real READ_ONLY OpsPilot operations diagnostic tools via Spring AI @Tool annotations
 * and ToolCallbackProvider over standard MCP 2025-03-26 Streamable HTTP (Stateless) at POST /mcp.
 *
 * SECURITY: High-risk write tools (e.g., kill_slow_query, evict_cache_key) are intentionally NOT
 * exposed directly on MCP; they remain strictly behind OpsPilot's HITL approval gate.
 */
@Component
public class McpOpsToolBridge {

    public static final List<String> EXPOSED_MCP_TOOLS = List.of(
            "query_slow_sql",
            "query_db_lock_waits",
            "query_db_connection_pool",
            "query_table_indexes",
            "explain_sql_plan",
            "query_redis_memory_stats",
            "query_redis_slowlog",
            "query_redis_hotkeys",
            "query_metrics",
            "query_jvm_gc_stats",
            "query_thread_pool_stats",
            "list_k8s_pods",
            "query_error_logs",
            "list_deployments",
            "diff_release_commits"
    );

    private final OpsToolRegistry toolRegistry;

    public McpOpsToolBridge(OpsToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    @Tool(name = "query_slow_sql", description = "查询 PostgreSQL 当前活跃慢查询（pg_stat_activity）")
    public ToolExecutionResult querySlowSql(
            @ToolParam(required = false, description = "可选：微服务或数据库名称") String service
    ) {
        return invoke("query_slow_sql", optionalMap("service", service));
    }

    @Tool(name = "query_db_lock_waits", description = "查询 PostgreSQL 当前未授予的锁等待记录（pg_locks）")
    public ToolExecutionResult queryDbLockWaits() {
        return invoke("query_db_lock_waits", Map.of());
    }

    @Tool(name = "query_db_connection_pool", description = "查询 PostgreSQL 会话分布与 HikariCP 实时连接池状态")
    public ToolExecutionResult queryDbConnectionPool() {
        return invoke("query_db_connection_pool", Map.of());
    }

    @Tool(name = "query_table_indexes", description = "查询 PostgreSQL public schema 下的真实索引定义（pg_indexes）")
    public ToolExecutionResult queryTableIndexes(
            @ToolParam(required = false, description = "可选：目标表名") String tableName
    ) {
        return invoke("query_table_indexes", optionalMap("tableName", tableName));
    }

    @Tool(name = "explain_sql_plan", description = "对只读 SELECT SQL 执行真实 PostgreSQL EXPLAIN 执行计划分析（严禁写操作与多语句）")
    public ToolExecutionResult explainSqlPlan(
            @ToolParam(description = "待分析的只读 SELECT SQL 语句") String sql
    ) {
        return invoke("explain_sql_plan", optionalMap("sql", sql));
    }

    @Tool(name = "query_redis_memory_stats", description = "查询 Redis 实时内存占用、连接数、命中率与 QPS（INFO）")
    public ToolExecutionResult queryRedisMemoryStats() {
        return invoke("query_redis_memory_stats", Map.of());
    }

    @Tool(name = "query_redis_slowlog", description = "查询 Redis 最近 10 条慢命令日志（SLOWLOG GET 10）")
    public ToolExecutionResult queryRedisSlowlog() {
        return invoke("query_redis_slowlog", Map.of());
    }

    @Tool(name = "query_redis_hotkeys", description = "通过有界 SCAN 采样 Redis key 并按体积排序返回热点/大键候选")
    public ToolExecutionResult queryRedisHotkeys() {
        return invoke("query_redis_hotkeys", Map.of());
    }

    @Tool(name = "query_metrics", description = "查询实时 JVM 堆内存、活跃线程数与 PostgreSQL 活跃查询等核心指标")
    public ToolExecutionResult queryMetrics(
            @ToolParam(required = false, description = "可选：微服务名称") String service
    ) {
        return invoke("query_metrics", optionalMap("service", service));
    }

    @Tool(name = "query_jvm_gc_stats", description = "读取当前 JVM GC 收集器次数、耗时及堆/非堆内存统计")
    public ToolExecutionResult queryJvmGcStats() {
        return invoke("query_jvm_gc_stats", Map.of());
    }

    @Tool(name = "query_thread_pool_stats", description = "读取当前 JVM 实时线程数、峰值、守护线程与死锁检测结果")
    public ToolExecutionResult queryThreadPoolStats() {
        return invoke("query_thread_pool_stats", Map.of());
    }

    @Tool(name = "list_k8s_pods", description = "列出本机正在运行的 Docker 容器状态（镜像、运行状态、端口映射）")
    public ToolExecutionResult listK8sPods() {
        return invoke("list_k8s_pods", Map.of());
    }

    @Tool(name = "query_error_logs", description = "读取指定容器最近 60 行实时日志并筛选 ERROR/WARN/FATAL 片段")
    public ToolExecutionResult queryErrorLogs(
            @ToolParam(required = false, description = "容器或服务名，如 postgres / redis") String service
    ) {
        return invoke("query_error_logs", optionalMap("service", service));
    }

    @Tool(name = "list_deployments", description = "读取目标 Git 仓库最近 8 条真实提交发布记录")
    public ToolExecutionResult listDeployments() {
        return invoke("list_deployments", Map.of());
    }

    @Tool(name = "diff_release_commits", description = "获取目标 Git 仓库 HEAD 最近一次变更文件统计（git show --stat）")
    public ToolExecutionResult diffReleaseCommits() {
        return invoke("diff_release_commits", Map.of());
    }

    private ToolExecutionResult invoke(String toolName, Map<String, Object> args) {
        String callId = "mcp-" + UUID.randomUUID().toString().substring(0, 8);
        return toolRegistry.findByName(toolName)
                .map(t -> t.execute(callId, args))
                .orElseGet(() -> ToolExecutionResult.fail(callId, toolName, "Tool not registered: " + toolName, 0));
    }

    private Map<String, Object> optionalMap(String key, String value) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (value != null && !value.isBlank()) {
            args.put(key, value.trim());
        }
        return args;
    }

    @Configuration
    static class McpToolCallbackConfig {
        @Bean
        ToolCallbackProvider opsPilotToolCallbackProvider(McpOpsToolBridge bridge) {
            return MethodToolCallbackProvider.builder().toolObjects(bridge).build();
        }
    }
}
