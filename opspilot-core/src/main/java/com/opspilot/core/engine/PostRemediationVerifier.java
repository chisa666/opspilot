package com.opspilot.core.engine;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.core.live.ChaosLabService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verifies post-remediation service recovery automatically after approved high-risk write tools execute.
 * Prevents the Agent from blindly reporting COMPLETED without checking whether the target actually recovered.
 */
@Component
public class PostRemediationVerifier {

    public static final String STATUS_SIMULATED = "SIMULATED";
    public static final String STATUS_MITIGATED = "MITIGATED";
    public static final String STATUS_RECOVERED = "RECOVERED";
    public static final String STATUS_NOT_RECOVERED = "NOT_RECOVERED";
    public static final String STATUS_MANUAL_CONFIRM = "MANUAL_CONFIRM_REQUIRED";
    public static final String STATUS_NOT_APPLICABLE = "NOT_APPLICABLE";

    private final ChaosLabService chaosLabService;
    private final String telemetryMode;

    public PostRemediationVerifier(
            ChaosLabService chaosLabService,
            @Value("${opspilot.telemetry.mode:simulated}") String telemetryMode
    ) {
        this.chaosLabService = chaosLabService;
        this.telemetryMode = telemetryMode;
    }

    public record VerificationOutcome(
            String status,
            String summary,
            Map<String, Object> evidence,
            long latencyMs
    ) {
    }

    public VerificationOutcome verify(ApprovalRequest approval, ToolExecutionResult writeResult, boolean dryRun) {
        long t0 = System.currentTimeMillis();
        String toolName = approval.toolName();
        Map<String, Object> args = approval.arguments() == null ? Map.of() : approval.arguments();

        if (writeResult == null || !writeResult.success()) {
            String msg = writeResult == null ? "无执行结果" : (writeResult.summary() + " " + String.valueOf(writeResult.errorMessage()));
            if (msg.contains("UNKNOWN")) {
                return new VerificationOutcome(
                        STATUS_MANUAL_CONFIRM,
                        "写入操作处于 UNKNOWN 状态，需对账确认或人工核实恢复情况",
                        Map.of("tool", toolName, "reason", "UNKNOWN_EXECUTION"),
                        System.currentTimeMillis() - t0
                );
            }
            return new VerificationOutcome(
                    STATUS_NOT_RECOVERED,
                    "处置工具执行失败，目标尚未恢复：" + toolName,
                    Map.of("tool", toolName, "reason", "WRITE_FAILED"),
                    System.currentTimeMillis() - t0
            );
        }

        if (dryRun || !"live".equalsIgnoreCase(telemetryMode)) {
            String mode = dryRun ? "dry-run" : "simulated";
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("mode", mode);
            evidence.put("tool", toolName);
            evidence.put("verified", false);
            evidence.put("simulated", true);
            return new VerificationOutcome(
                    STATUS_SIMULATED,
                    "模拟执行完成（" + mode + " 模式，未执行真实恢复探测）：" + toolName,
                    evidence,
                    Math.max(1L, System.currentTimeMillis() - t0)
            );
        }

        // Live telemetry mode: probe real infrastructure target
        if ("kill_slow_query".equals(toolName)) {
            Map<String, Object> params = args.containsKey("queryThreadId")
                    ? Map.of("pid", args.get("queryThreadId")) : Map.of();
            Map<String, Object> probe = chaosLabService.verifyRecovery("pg-slow-query", params);
            return fromLiveProbe(toolName, "PostgreSQL 活跃慢查询探测", probe, t0);
        }
        if ("evict_cache_key".equals(toolName)) {
            Map<String, Object> params = args.containsKey("cacheKey")
                    ? Map.of("cacheKey", args.get("cacheKey")) : Map.of();
            Map<String, Object> probe = chaosLabService.verifyRecovery("redis-big-keys", params);
            return fromLiveProbe(toolName, "Redis 目标大键存在性探测", probe, t0);
        }
        if ("toggle_circuit_breaker".equals(toolName)) {
            Map<String, Object> probe = chaosLabService.verifyRecovery("thread-pool", Map.of());
            return fromLiveProbe(toolName, "Java 线程池与熔断状态探测", probe, t0);
        }

        Map<String, Object> manualEvidence = new LinkedHashMap<>();
        manualEvidence.put("mode", "live");
        manualEvidence.put("tool", toolName);
        manualEvidence.put("verified", false);
        manualEvidence.put("reason", "该真实处置工具暂未绑定自动恢复探测器，请人工复核核心业务指标");
        return new VerificationOutcome(
                STATUS_MANUAL_CONFIRM,
                "待人工确认恢复：" + toolName + " 未配置自动探测探针",
                manualEvidence,
                System.currentTimeMillis() - t0
        );
    }

    private VerificationOutcome fromLiveProbe(String toolName, String label, Map<String, Object> probe, long t0) {
        String probeStatus = String.valueOf(probe.getOrDefault("status", ""));
        boolean recovered = Boolean.TRUE.equals(probe.get("recovered"));
        Map<String, Object> evidence = new LinkedHashMap<>(probe);
        evidence.put("mode", "live");
        evidence.put("tool", toolName);
        evidence.put("verified", recovered);

        String status;
        String summary;
        if (STATUS_MITIGATED.equalsIgnoreCase(probeStatus)) {
            status = STATUS_MITIGATED;
            summary = label + "：已止损缓解（熔断/保护生效，待业务恢复探测）";
        } else if (recovered) {
            status = STATUS_RECOVERED;
            summary = label + "：已确认恢复";
        } else {
            status = STATUS_NOT_RECOVERED;
            summary = label + "：尚未恢复，请人工介入";
        }
        return new VerificationOutcome(status, summary, evidence, System.currentTimeMillis() - t0);
    }
}
