package com.opspilot.core.guardrail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.persistence.RunStateRepository;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Manages HITL approval gates and node checkpoints backed by durable JDBC persistence
 * with database-level atomic CAS status transition (preventing duplicate execution across instances).
 */
@Service
public class ApprovalService {

    private final RunStateRepository repository;
    private final ObjectMapper objectMapper;

    public ApprovalService(RunStateRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public CheckpointRecord saveCheckpoint(GraphState state, String nodeName) {
        repository.upsertRun(state);
        String cpId = "cp-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("runId", state.getRunId());
        snapshot.put("incidentId", state.getIncidentId());
        snapshot.put("serviceName", state.getServiceName());
        snapshot.put("stepCount", state.getStepCount());
        snapshot.put("totalTokens", state.getTotalTokens());
        snapshot.put("status", state.getStatus().name());
        snapshot.put("observationCount", state.getToolObservations().size());
        // Persist full GraphState snapshot for lossless restart rehydration (avoid self-cycle)
        CheckpointRecord previousCp = state.getLatestCheckpoint();
        state.setLatestCheckpoint(null);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> fullStateMap = objectMapper.convertValue(state, Map.class);
            snapshot.put("graphState", fullStateMap);
        } finally {
            state.setLatestCheckpoint(previousCp);
        }

        CheckpointRecord cp = new CheckpointRecord(
                cpId, state.getRunId(), state.getStepCount(), nodeName, snapshot, Instant.now()
        );
        repository.saveCheckpoint(cp);
        state.setLatestCheckpoint(cp);
        return cp;
    }

    public ApprovalRequest createApproval(
            GraphState state,
            CheckpointRecord checkpoint,
            String toolName,
            Map<String, Object> arguments,
            ToolRiskLevel riskLevel,
            String reason
    ) {
        String approvalId = "apr-" + UUID.randomUUID().toString().substring(0, 8);
        String idempotencyKey = buildIdempotencyKey(state.getRunId(), toolName, arguments);
        ApprovalRequest req = new ApprovalRequest(
                approvalId,
                state.getRunId(),
                checkpoint.checkpointId(),
                toolName,
                arguments == null ? Map.of() : Map.copyOf(arguments),
                riskLevel,
                reason,
                idempotencyKey,
                "PENDING",
                Instant.now()
        );
        repository.saveApproval(req);
        state.addApprovalHistory(req);
        return req;
    }

    /**
     * Atomically transitions an approval from PENDING to APPROVED or REJECTED using SQL CAS.
     * Throws NoSuchElementException (404) if missing, or IllegalStateException (409) if already decided.
     */
    public ApprovalRequest decide(String approvalId, boolean approved, String reviewer, String comment) {
        String newStatus = approved ? "APPROVED" : "REJECTED";
        boolean updated = repository.atomicUpdateApprovalStatus(
                approvalId, "PENDING", newStatus, reviewer, comment
        );
        if (!updated) {
            Optional<ApprovalRequest> existing = repository.findApprovalById(approvalId);
            if (existing.isEmpty()) {
                throw new NoSuchElementException("Approval request not found: " + approvalId);
            }
            throw new IllegalStateException("审批单 [" + approvalId + "] 已处理，当前状态: " + existing.get().status());
        }
        return repository.findApprovalById(approvalId)
                .orElseThrow(() -> new NoSuchElementException("Approval request not found after update: " + approvalId));
    }

    public Optional<ApprovalRequest> findById(String approvalId) {
        return repository.findApprovalById(approvalId);
    }

    public List<CheckpointRecord> listCheckpointsByRun(String runId) {
        return repository.findCheckpointsByRunId(runId);
    }

    public List<ApprovalRequest> listAll() {
        return repository.listApprovals(100);
    }

    public List<ApprovalRequest> listByRun(String runId) {
        return repository.listApprovalsByRunId(runId);
    }

    public static String buildIdempotencyKey(String runId, String toolName, Map<String, Object> arguments) {
        TreeMap<String, String> canonical = new TreeMap<>();
        if (arguments != null) {
            arguments.forEach((k, v) -> canonical.put(k, String.valueOf(v)));
        }
        String raw = runId + "|" + toolName + "|" + canonical;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return runId + ":" + toolName + ":" + HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (Exception ex) {
            return runId + ":" + toolName + ":" + Math.abs(raw.hashCode());
        }
    }
}
