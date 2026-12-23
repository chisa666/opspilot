package com.opspilot.core.llm;

import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Deterministic multi-step incident investigator that works without any external API key.
 * In Milestone 2 it collects 4-dim diagnostic evidence, proposes the appropriate HIGH_RISK_WRITE
 * remediation tool to trigger the HITL approval gate, and synthesizes a recovery or safe-fallback report.
 */
@Component
@ConditionalOnProperty(name = "opspilot.llm.mode", havingValue = "mock", matchIfMissing = true)
public class SimulatedLlmClient implements LlmClient {

    @Override
    public LlmResponse planNext(GraphState state, List<ToolDescriptor> availableTools) {
        Set<String> calledTools = state.getToolObservations().stream()
                .map(ToolExecutionResult::toolName)
                .collect(Collectors.toSet());

        Map<String, Object> baseArgs = new LinkedHashMap<>();
        if (state.getIncidentId() != null && !state.getIncidentId().isBlank()) {
            baseArgs.put("incidentId", state.getIncidentId());
        }
        if (state.getServiceName() != null && !state.getServiceName().isBlank()) {
            baseArgs.put("service", state.getServiceName());
        }

        if (!calledTools.contains("query_metrics")) {
            return LlmResponse.toolCall(
                    "收到告警，第一步先查询服务实时监控指标（P99、错误率、连接池、CPU/JVM）以确认故障表现面。",
                    "query_metrics",
                    baseArgs,
                    320,
                    56
            );
        }

        if (!calledTools.contains("query_error_logs")) {
            return LlmResponse.toolCall(
                    "已获取监控异常指标，下一步检索最近 ERROR/WARN 报错日志定位直接故障信号。",
                    "query_error_logs",
                    baseArgs,
                    480,
                    64
            );
        }

        if (!calledTools.contains("list_deployments")) {
            return LlmResponse.toolCall(
                    "已获取异常日志，检查最近发布与配置变更记录，判断是否存在变更相关性。",
                    "list_deployments",
                    baseArgs,
                    610,
                    58
            );
        }

        if (!calledTools.contains("query_slow_sql")) {
            return LlmResponse.toolCall(
                    "排查数据库层面风险，调用慢 SQL 分析工具确认是否存在全表扫描或热点查询。",
                    "query_slow_sql",
                    baseArgs,
                    720,
                    52
            );
        }

        // Propose HIGH_RISK_WRITE remediation once if not yet attempted/decided
        Optional<RemediationPlan> remediationOpt = inferRemediation(state);
        if (remediationOpt.isPresent()) {
            RemediationPlan plan = remediationOpt.get();
            boolean alreadyHandled = calledTools.contains(plan.toolName());
            if (!alreadyHandled) {
                return LlmResponse.toolCall(
                        "已完成四维只读取证并锁定根因，拟执行高危处置工具 `" + plan.toolName()
                                + "` 进行应急止血（将自动触发 HITL 人工审批门禁与幂等锁保护）。",
                        plan.toolName(),
                        plan.args(),
                        810,
                        72
                );
            }
        }

        String report = synthesizeReport(state, remediationOpt.orElse(null));
        return LlmResponse.answer(
                "已完成诊断取证、应急处置审批闭环，生成最终根因报告与复盘建议。",
                report,
                890,
                220
        );
    }

    private Optional<RemediationPlan> inferRemediation(GraphState state) {
        String combined = state.getToolObservations().stream()
                .map(o -> o.toolName() + " " + o.data())
                .collect(Collectors.joining(" "));

        if (combined.contains("v2.4.1") || combined.contains("Full Table Scan") || combined.contains("HikariPool")) {
            return Optional.of(new RemediationPlan(
                    "rollback_release",
                    Map.of("service", "order-service", "targetVersion", "v2.4.0"),
                    "最近发布的 **`v2.4.1`** 版本引入缺少联合索引的全表扫描慢 SQL，高并发下耗尽 **HikariCP 数据库连接池（50/50）**，导致 P99 飙升至 4.2s 及 HTTP 500 错误率达 18.4%。"
            ));
        }
        if (combined.contains("product:detail:10086") || combined.contains("Cache miss burst")) {
            return Optional.of(new RemediationPlan(
                    "update_rate_limit",
                    Map.of("service", "product-service", "resource", "product:detail:10086", "qpsLimit", 5000),
                    "大促热点商品 key **`product:detail:10086`** 过期击穿引发 Redis 单分片热点与穿透，MySQL CPU 被打满至 99.1%。"
            ));
        }
        if (combined.contains("OutOfMemoryError") || combined.contains("v5.0.3") || combined.contains("AuditCache")) {
            return Optional.of(new RemediationPlan(
                    "rollback_release",
                    Map.of("service", "payment-service", "targetVersion", "v5.0.2"),
                    "**`v5.0.3`** 新增静态无界 `ConcurrentHashMap` 缓存 `AuditCache` 未设置淘汰策略，造成堆内存泄漏与频繁 Full GC / OOM。"
            ));
        }
        if (combined.contains("risk-engine") || combined.contains("v1.9.4") || combined.contains("Tomcat thread pool")) {
            return Optional.of(new RemediationPlan(
                    "rollback_release",
                    Map.of("service", "checkout-service", "targetVersion", "v1.9.3"),
                    "下游 `risk-engine` 抖动叠加 **`v1.9.4`** 放宽超时至 8s、开启 3 次重试并关闭熔断器，造成 `checkout-service` 线程池耗尽引发级联雪崩。"
            ));
        }
        if (combined.contains("global.qps.limit") || combined.contains("429") || combined.contains("cfg-20261223-1904")) {
            return Optional.of(new RemediationPlan(
                    "update_rate_limit",
                    Map.of("service", "gateway-service", "resource", "global-api", "qpsLimit", 30000),
                    "网关配置变更 `cfg-20261223-1904` 误将 `global.qps.limit` 从 `30000` 调整为 `5000`，引发大面积 429 限流风暴。"
            ));
        }
        return Optional.empty();
    }

    private String synthesizeReport(GraphState state, RemediationPlan plan) {
        String service = state.getServiceName() == null ? "目标服务" : state.getServiceName();
        String incidentId = state.getIncidentId() == null ? "CUSTOM" : state.getIncidentId();

        StringBuilder sb = new StringBuilder();
        sb.append("## 故障诊断与应急处置报告（").append(incidentId).append(" / ").append(service).append("）\n\n");

        sb.append("### 1. 根因结论\n");
        if (plan != null) {
            sb.append("- **判定根因**：").append(plan.rootCause()).append("\n");
        } else {
            sb.append("- **判定根因**：已收集现有告警上下文，未匹配到预置故障指纹，请切换 `OPSPILOT_LLM_MODE=openai` 开启实时大模型分析。\n");
        }

        sb.append("\n### 2. 关键证据链\n");
        for (ToolExecutionResult obs : state.getToolObservations()) {
            sb.append("- `").append(obs.toolName()).append("` (").append(obs.latencyMs()).append("ms, ")
                    .append(obs.success() ? "OK" : "REJECTED/FAIL").append("): ")
                    .append(obs.summary()).append("\n");
        }

        sb.append("\n### 3. 应急处置结果（HITL 审批闭环）\n");
        if (plan != null) {
            Optional<ToolExecutionResult> remObs = state.getToolObservations().stream()
                    .filter(o -> o.toolName().equals(plan.toolName()))
                    .findFirst();
            if (remObs.isPresent() && remObs.get().success()) {
                sb.append("- **已执行并验证**：`").append(plan.toolName()).append("` 参数=").append(plan.args()).append("\n");
                sb.append("- 执行结果：").append(remObs.get().summary()).append("\n");
            } else if (remObs.isPresent()) {
                sb.append("- **未执行变更（人工审批拒绝）**：`").append(plan.toolName()).append("` —— ").append(remObs.get().summary()).append("\n");
                sb.append("- 人工处置参考命令：请由值班工程师核验后手动执行 `").append(plan.toolName()).append("` ").append(plan.args()).append("\n");
            }
        } else {
            sb.append("- 建议结合监控与链路追踪继续缩小异常依赖范围。\n");
        }

        sb.append("\n### 4. Tool RAG 与成本摘要\n");
        if (!state.getRoutingMetrics().isEmpty()) {
            sb.append("- 工具目录：").append(state.getRoutingMetrics().get("totalToolCount"))
                    .append(" → 动态召回 Top-").append(state.getRoutingMetrics().get("selectedToolCount"))
                    .append("，节省 Tool Schema Token **").append(state.getRoutingMetrics().get("tokenSavedPct")).append("%**\n");
        }
        sb.append("- 后续复盘建议沉淀至 `pgvector` 长期故障记忆库，供未来相似告警快速召回。\n");
        return sb.toString();
    }

    private record RemediationPlan(String toolName, Map<String, Object> args, String rootCause) {
    }

    @Override
    public String mode() {
        return "mock";
    }
}
