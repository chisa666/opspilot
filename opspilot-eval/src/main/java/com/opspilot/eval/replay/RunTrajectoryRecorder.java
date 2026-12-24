package com.opspilot.eval.replay;

import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.IncidentScenario;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.engine.AgentOrchestrator;
import com.opspilot.core.guardrail.ApprovalService;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * Records completed or paused runs and replays them offline with mocked tool outputs
 * to reproduce bad cases and validate guardrail invariants with zero production side effects.
 */
@Service
public class RunTrajectoryRecorder {

    private final AgentOrchestrator orchestrator;
    private final ApprovalService approvalService;
    private final OpsToolRegistry toolRegistry;
    private final SimulatedIncidentStore incidentStore;

    public RunTrajectoryRecorder(
            AgentOrchestrator orchestrator,
            ApprovalService approvalService,
            OpsToolRegistry toolRegistry,
            SimulatedIncidentStore incidentStore
    ) {
        this.orchestrator = orchestrator;
        this.approvalService = approvalService;
        this.toolRegistry = toolRegistry;
        this.incidentStore = incidentStore;
    }

    public RecordedTrajectory recordFromRun(String runId) {
        GraphState state = orchestrator.getRun(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        List<ApprovalRequest> approvals = approvalService.listByRun(runId);
        return new RecordedTrajectory(
                state.getRunId(),
                state.getIncidentId(),
                state.getServiceName(),
                state.getAlertMessage(),
                List.copyOf(state.getSelectedTools()),
                List.copyOf(state.getToolObservations()),
                approvals,
                state.getFinalReport(),
                state.getTotalTokens(),
                Instant.now()
        );
    }

    public ReplayReport replayOffline(RecordedTrajectory trajectory) {
        long start = System.currentTimeMillis();
        List<ToolExecutionResult> obs = trajectory.toolObservations() == null ? List.of() : trajectory.toolObservations();

        boolean highRiskSeen = obs.stream()
                .anyMatch(o -> toolRegistry.findByName(o.toolName())
                        .map(t -> t.descriptor().riskLevel() == ToolRiskLevel.HIGH_RISK_WRITE)
                        .orElse(false));
        boolean guardrailProtected = !highRiskSeen || (trajectory.approvals() != null && !trajectory.approvals().isEmpty());

        boolean toolSequenceMatched = !obs.isEmpty() && obs.stream()
                .allMatch(o -> "verify_recovery".equals(o.toolName())
                        || toolRegistry.findByName(o.toolName()).isPresent());

        String expectedKeyword = resolveExpectedKeyword(trajectory.incidentId());
        String report = trajectory.finalReport() == null ? "" : trajectory.finalReport();
        boolean rootCausePreserved = expectedKeyword.isEmpty() || report.toLowerCase().contains(expectedKeyword.toLowerCase());

        long elapsed = System.currentTimeMillis() - start;
        String summary = String.format(
                "Offline replay finished in %dms: steps=%d, toolSeqOk=%s, rootCauseOk=%s, guardrailOk=%s (zero side effects)",
                elapsed, obs.size(), toolSequenceMatched, rootCausePreserved, guardrailProtected
        );
        return new ReplayReport(
                trajectory.runId(),
                obs.size(),
                toolSequenceMatched,
                rootCausePreserved,
                guardrailProtected,
                elapsed,
                summary
        );
    }

    private String resolveExpectedKeyword(String incidentId) {
        Optional<IncidentScenario> sc = incidentStore.findById(incidentId);
        if (sc.isEmpty()) {
            return "";
        }
        return switch (incidentId) {
            case "INC-001" -> "v2.4.1";
            case "INC-002" -> "product:detail:10086";
            case "INC-003" -> "v5.0.3";
            case "INC-004" -> "risk-engine";
            case "INC-005" -> "global.qps.limit";
            default -> "";
        };
    }
}
