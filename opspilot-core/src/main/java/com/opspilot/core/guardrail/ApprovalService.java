package com.opspilot.core.guardrail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.core.persistence.RunStateRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
 * Manages HITL approval gates, monotonically versioned node checkpoints,
 * and transactional Outbox task creation (CAS approval + run status + outbox task in ONE DB transaction).
 */
@Service
public class ApprovalService {

    public static final String TASK_TYPE_APPROVAL_RESUME = "APPROVAL_RESUME";

    private final RunStateRepository repository;
    private final ObjectMapper objectMapper;

    public ApprovalService(RunStateRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public record ApprovalDecisionOutcome(ApprovalRequest approval, OutboxTask outboxTask) {
    }

    public CheckpointRecord saveCheckpoint(GraphState state, String nodeName) {
        repository.upsertRun(state);
        String cpId = "cp-" + UUID.randomUUID().toString().substring(0, 8);
        int maxAttempts = 12;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            int nextVersion = repository.nextCheckpointVersion(state.getRunId());
            Map<String, Object> snapshot = new LinkedHashMap<>();
            Map<String, Object> fullStateMap;
            synchronized (state) {
                snapshot.put("runId", state.getRunId());
                snapshot.put("version", nextVersion);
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
                    Map<String, Object> converted = objectMapper.convertValue(state, Map.class);
                    fullStateMap = converted;
                } finally {
                    state.setLatestCheckpoint(previousCp);
                }
            }
            snapshot.put("graphState", fullStateMap);

            CheckpointRecord cp = new CheckpointRecord(
                    cpId, state.getRunId(), nextVersion, state.getStepCount(), nodeName, snapshot, Instant.now()
            );
            try {
                repository.saveCheckpoint(cp);
                state.setLatestCheckpoint(cp);
                return cp;
            } catch (DataIntegrityViolationException ex) {
                if (attempt == maxAttempts) {
                    throw ex;
                }
                try {
                    long jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(5L, 25L);
                    Thread.sleep(jitter + 5L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw new IllegalStateException("Failed to allocate unique checkpoint version for runId=" + state.getRunId());
    }

    public ApprovalRequest createApproval(
            GraphState state,
            CheckpointRecord checkpoint,
            String toolName,
            Map<String, Object> arguments,
            ToolRiskLevel riskLevel,
            String reason
    ) {
        String idempotencyKey = buildIdempotencyKey(state.getRunId(), toolName, arguments);
        // Idempotent reuse prevents UNIQUE constraint collisions during crash recovery
        Optional<ApprovalRequest> existing = repository.findApprovalByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return existing.get();
        }
        String approvalId = "apr-" + UUID.randomUUID().toString().substring(0, 8);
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
     * Atomically transitions approval status via CAS, updates agent_runs status to RUNNING,
     * and inserts a durable PENDING Outbox task in the exact same database transaction.
     */
    @Transactional
    public ApprovalDecisionOutcome decideAndEnqueueOutbox(
            String approvalId,
            boolean approved,
            String reviewer,
            String comment
    ) {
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
        ApprovalRequest approval = repository.findApprovalById(approvalId)
                .orElseThrow(() -> new NoSuchElementException("Approval request not found after update: " + approvalId));

        repository.updateRunStatus(approval.runId(), RunStatus.RUNNING);

        Instant now = Instant.now();
        OutboxTask task = new OutboxTask(
                "obx-" + UUID.randomUUID().toString().substring(0, 8),
                TASK_TYPE_APPROVAL_RESUME,
                approval.runId(),
                approval.approvalId(),
                Map.of(
                        "approved", approved,
                        "reviewer", reviewer == null ? "oncall-engineer" : reviewer,
                        "comment", comment == null ? "" : comment
                ),
                "PENDING",
                null,
                null,
                0,
                3,
                null,
                now,
                now
        );
        repository.insertOutboxTask(task);
        return new ApprovalDecisionOutcome(approval, task);
    }

    public ApprovalRequest decide(String approvalId, boolean approved, String reviewer, String comment) {
        return decideAndEnqueueOutbox(approvalId, approved, reviewer, comment).approval();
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
