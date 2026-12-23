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

import java.util.Map;
import java.util.UUID;

/**
 * Exposes core OpsPilot operations tools via Spring AI @Tool annotations and ToolCallbackProvider
 * so enabling spring.ai.mcp.server.enabled=true serves them over standard MCP WebMVC transport.
 */
@Component
public class McpOpsToolBridge {

    private final OpsToolRegistry toolRegistry;

    public McpOpsToolBridge(OpsToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    @Tool(description = "查询指定微服务实时监控指标（P99延迟、错误率、CPU、JVM堆、连接池、QPS）")
    public ToolExecutionResult queryMetrics(
            @ToolParam(description = "故障场景ID，如 INC-001") String incidentId,
            @ToolParam(description = "微服务名称，如 order-service") String service
    ) {
        return invoke("query_metrics", Map.of("incidentId", nullToEmpty(incidentId), "service", nullToEmpty(service)));
    }

    @Tool(description = "检索微服务最近的 ERROR/WARN 报错日志片段")
    public ToolExecutionResult queryErrorLogs(
            @ToolParam(description = "故障场景ID，如 INC-001") String incidentId,
            @ToolParam(description = "微服务名称，如 order-service") String service
    ) {
        return invoke("query_error_logs", Map.of("incidentId", nullToEmpty(incidentId), "service", nullToEmpty(service)));
    }

    @Tool(description = "查询微服务最近的发布版本与配置变更记录")
    public ToolExecutionResult listDeployments(
            @ToolParam(description = "故障场景ID，如 INC-001") String incidentId,
            @ToolParam(description = "微服务名称，如 order-service") String service
    ) {
        return invoke("list_deployments", Map.of("incidentId", nullToEmpty(incidentId), "service", nullToEmpty(service)));
    }

    @Tool(description = "查询数据库慢 SQL 执行摘要、扫描行数与索引命中情况")
    public ToolExecutionResult querySlowSql(
            @ToolParam(description = "故障场景ID，如 INC-001") String incidentId,
            @ToolParam(description = "微服务名称，如 order-service") String service
    ) {
        return invoke("query_slow_sql", Map.of("incidentId", nullToEmpty(incidentId), "service", nullToEmpty(service)));
    }

    @Tool(description = "查询 Redis 集群热键（HotKey）与单分片 QPS")
    public ToolExecutionResult queryRedisHotkeys(
            @ToolParam(description = "故障场景ID，如 INC-002") String incidentId,
            @ToolParam(description = "微服务名称，如 product-service") String service
    ) {
        return invoke("query_redis_hotkeys", Map.of("incidentId", nullToEmpty(incidentId), "service", nullToEmpty(service)));
    }

    private ToolExecutionResult invoke(String toolName, Map<String, Object> args) {
        String callId = "mcp-" + UUID.randomUUID().toString().substring(0, 8);
        return toolRegistry.findByName(toolName)
                .map(t -> t.execute(callId, args))
                .orElseGet(() -> ToolExecutionResult.fail(callId, toolName, "Tool not registered: " + toolName, 0));
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    @Configuration
    static class McpToolCallbackConfig {
        @Bean
        ToolCallbackProvider opsPilotToolCallbackProvider(McpOpsToolBridge bridge) {
            return MethodToolCallbackProvider.builder().toolObjects(bridge).build();
        }
    }
}
