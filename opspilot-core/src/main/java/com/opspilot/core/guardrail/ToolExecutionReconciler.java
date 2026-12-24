package com.opspilot.core.guardrail;

import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.core.live.ThreadPoolChaosTargetService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Reconciles UNKNOWN-state high-risk write executions against real external target state
 * before allowing any retry, preventing blind duplicate mutations after mid-flight crashes.
 */
@Component
public class ToolExecutionReconciler {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutionReconciler.class);

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectProvider<ThreadPoolChaosTargetService> threadPoolTargetProvider;
    private final String telemetryMode;

    public ToolExecutionReconciler(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<ThreadPoolChaosTargetService> threadPoolTargetProvider,
            @Value("${opspilot.telemetry.mode:simulated}") String telemetryMode
    ) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.redisTemplateProvider = redisTemplateProvider;
        this.threadPoolTargetProvider = threadPoolTargetProvider;
        this.telemetryMode = telemetryMode;
    }

    public record ReconciliationOutcome(
            boolean resolved,
            ToolExecutionResult reconciledResult,
            String note
    ) {
    }

    public ReconciliationOutcome reconcileUnknown(ToolExecutionRecord record) {
        String toolName = record.toolName();
        Map<String, Object> args = record.arguments() == null ? Map.of() : record.arguments();

        if (!"live".equalsIgnoreCase(telemetryMode)) {
            return new ReconciliationOutcome(
                    false,
                    null,
                    "当前为 " + telemetryMode + " 模式，无法自动核实外部目标状态，拒绝盲目重试，请人工核实"
            );
        }

        if ("kill_slow_query".equals(toolName)) {
            return reconcileKillSlowQuery(record, args);
        }
        if ("evict_cache_key".equals(toolName)) {
            return reconcileEvictCacheKey(record, args);
        }
        if ("toggle_circuit_breaker".equals(toolName)) {
            return reconcileCircuitBreaker(record, args);
        }

        return new ReconciliationOutcome(
                false,
                null,
                "工具 [" + toolName + "] 暂未注册自动对账探测器，拒绝盲目重试，请人工核实"
        );
    }

    private ReconciliationOutcome reconcileKillSlowQuery(ToolExecutionRecord record, Map<String, Object> args) {
        JdbcTemplate jdbc = jdbcTemplateProvider.getIfAvailable();
        if (jdbc == null) {
            return new ReconciliationOutcome(false, null, "JdbcTemplate 不可用，无法对账 PostgreSQL 会话");
        }
        int pid;
        try {
            pid = Integer.parseInt(String.valueOf(args.get("queryThreadId")).trim());
        } catch (Exception ex) {
            return new ReconciliationOutcome(false, null, "参数 queryThreadId 无效，无法自动对账");
        }
        try {
            Integer activeCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE pid = ?",
                    Integer.class,
                    pid
            );
            if (activeCount != null && activeCount == 0) {
                String summary = "对账确认目标 PID=" + pid + " 已不在活跃会话中，判定上次终止已生效，跳过重复执行";
                ToolExecutionResult result = ToolExecutionResult.ok(
                        record.executionId(),
                        record.toolName(),
                        summary,
                        Map.of("reconciled", true, "pid", pid, "terminated", true, "source", "postgresql:reconcile"),
                        0L
                );
                log.info("Reconciled UNKNOWN kill_slow_query executionId={} pid={}", record.executionId(), pid);
                return new ReconciliationOutcome(true, result, summary);
            }
            return new ReconciliationOutcome(false, null, "目标 PID=" + pid + " 仍在活跃会话中，无法确认上次终止结果，请人工确认后处理");
        } catch (Exception ex) {
            return new ReconciliationOutcome(false, null, "PostgreSQL 对账查询异常: " + ex.getMessage());
        }
    }

    private ReconciliationOutcome reconcileEvictCacheKey(ToolExecutionRecord record, Map<String, Object> args) {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        if (rt == null) {
            return new ReconciliationOutcome(false, null, "Redis 连接不可用，无法对账缓存键状态");
        }
        String cacheKey = String.valueOf(args.getOrDefault("cacheKey", "")).trim();
        if (cacheKey.isEmpty()) {
            return new ReconciliationOutcome(false, null, "参数 cacheKey 为空，无法自动对账");
        }
        try {
            Boolean exists = rt.hasKey(cacheKey);
            if (Boolean.FALSE.equals(exists)) {
                String summary = "对账确认目标 Key=" + cacheKey + " 已不存在，判定上次清理已生效，跳过重复执行";
                ToolExecutionResult result = ToolExecutionResult.ok(
                        record.executionId(),
                        record.toolName(),
                        summary,
                        Map.of("reconciled", true, "cacheKey", cacheKey, "deleted", true, "source", "redis:reconcile"),
                        0L
                );
                log.info("Reconciled UNKNOWN evict_cache_key executionId={} key={}", record.executionId(), cacheKey);
                return new ReconciliationOutcome(true, result, summary);
            }
            return new ReconciliationOutcome(false, null, "目标 Key=" + cacheKey + " 仍存在，请人工确认是否重新清理");
        } catch (Exception ex) {
            return new ReconciliationOutcome(false, null, "Redis 对账查询异常: " + ex.getMessage());
        }
    }

    private ReconciliationOutcome reconcileCircuitBreaker(ToolExecutionRecord record, Map<String, Object> args) {
        ThreadPoolChaosTargetService target = threadPoolTargetProvider.getIfAvailable();
        if (target == null) {
            return new ReconciliationOutcome(false, null, "ThreadPoolChaosTargetService 不可用，无法对账熔断状态");
        }
        String desiredState = String.valueOf(args.getOrDefault("state", "OPEN")).trim().toUpperCase();
        boolean desiredOpen = "OPEN".equals(desiredState);
        boolean actualOpen = target.isCircuitBreakerOpen();
        if (actualOpen == desiredOpen) {
            String summary = "对账确认 order-worker 熔断开关已处于目标状态=" + desiredState + "，跳过重复执行";
            ToolExecutionResult result = ToolExecutionResult.ok(
                    record.executionId(),
                    record.toolName(),
                    summary,
                    Map.of("reconciled", true, "circuitState", desiredState, "source", "java:reconcile"),
                    0L
            );
            return new ReconciliationOutcome(true, result, summary);
        }
        return new ReconciliationOutcome(false, null, "熔断状态不一致（期望=" + desiredState + "，实际=" + (actualOpen ? "OPEN" : "CLOSED") + "），请人工确认");
    }
}
