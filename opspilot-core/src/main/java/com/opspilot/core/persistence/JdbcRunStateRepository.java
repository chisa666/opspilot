package com.opspilot.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.OutboxTask;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.RunSummary;
import com.opspilot.common.model.ToolExecutionRecord;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolExecutionStatus;
import com.opspilot.common.model.ToolRiskLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Dual-mode JDBC repository working seamlessly on real PostgreSQL 17 (JSONB) and H2 (CLOB).
 * Supports monotonic checkpoint versions, transactional outbox tasks with leases,
 * and durable tool execution fact records for UNKNOWN-state reconciliation.
 */
@Repository
public class JdbcRunStateRepository implements RunStateRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcRunStateRepository.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final boolean postgres;
    private final String jsonParam;

    public JdbcRunStateRepository(DataSource dataSource, JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.postgres = detectPostgres(dataSource);
        this.jsonParam = this.postgres ? "CAST(? AS jsonb)" : "?";
        log.info("Initialized JdbcRunStateRepository with backendMode={}", backendMode());
    }

    private boolean detectPostgres(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            log.warn("Could not detect database product name, defaulting to non-postgres mode", ex);
            return false;
        }
    }

    @Override
    public void upsertRun(GraphState state) {
        int updated = jdbcTemplate.update(
                """
                UPDATE agent_runs
                SET incident_id = ?, alert_message = ?, status = ?, step_count = ?,
                    total_tokens = ?, final_report = ?, error_message = ?, updated_at = CURRENT_TIMESTAMP
                WHERE run_id = ?
                """,
                state.getIncidentId(),
                state.getAlertMessage(),
                state.getStatus().name(),
                state.getStepCount(),
                state.getTotalTokens(),
                state.getFinalReport(),
                state.getErrorMessage(),
                state.getRunId()
        );
        if (updated == 0) {
            jdbcTemplate.update(
                    """
                    INSERT INTO agent_runs
                        (run_id, incident_id, alert_message, status, step_count, total_tokens,
                         final_report, error_message, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    state.getRunId(),
                    state.getIncidentId(),
                    state.getAlertMessage(),
                    state.getStatus().name(),
                    state.getStepCount(),
                    state.getTotalTokens(),
                    state.getFinalReport(),
                    state.getErrorMessage(),
                    toTimestamp(state.getCreatedAt()),
                    toTimestamp(state.getUpdatedAt())
            );
        }
    }

    @Override
    public void updateRunStatus(String runId, RunStatus status) {
        jdbcTemplate.update(
                "UPDATE agent_runs SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE run_id = ?",
                status.name(),
                runId
        );
    }

    @Override
    public Optional<GraphState> findRunById(String runId) {
        Optional<CheckpointRecord> latestCp = findLatestCheckpoint(runId);
        if (latestCp.isPresent()) {
            Object rawState = latestCp.get().stateSnapshot().get("graphState");
            if (rawState != null) {
                try {
                    GraphState rehydrated = objectMapper.convertValue(rawState, GraphState.class);
                    rehydrated.setLatestCheckpoint(latestCp.get());
                    return Optional.of(rehydrated);
                } catch (Exception ex) {
                    log.warn("Failed to rehydrate GraphState from checkpoint for runId={}", runId, ex);
                }
            }
        }

        List<GraphState> list = jdbcTemplate.query(
                "SELECT * FROM agent_runs WHERE run_id = ?",
                (rs, rowNum) -> {
                    GraphState s = new GraphState(
                            rs.getString("run_id"),
                            rs.getString("incident_id"),
                            null,
                            rs.getString("alert_message")
                    );
                    s.setStatus(RunStatus.valueOf(rs.getString("status")));
                    s.setStepCount(rs.getInt("step_count"));
                    s.setTotalTokens(rs.getInt("total_tokens"));
                    s.setFinalReport(rs.getString("final_report"));
                    s.setErrorMessage(rs.getString("error_message"));
                    s.setCreatedAt(toInstant(rs.getTimestamp("created_at")));
                    s.setUpdatedAt(toInstant(rs.getTimestamp("updated_at")));
                    return s;
                },
                runId
        );
        return list.stream().findFirst();
    }

    @Override
    public List<RunSummary> listRecentRuns(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                """
                SELECT run_id, incident_id, alert_message, status, step_count, total_tokens, created_at, updated_at
                FROM agent_runs
                ORDER BY created_at DESC
                LIMIT ?
                """,
                (rs, rowNum) -> new RunSummary(
                        rs.getString("run_id"),
                        rs.getString("incident_id"),
                        rs.getString("alert_message"),
                        RunStatus.valueOf(rs.getString("status")),
                        rs.getInt("step_count"),
                        rs.getInt("total_tokens"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at"))
                ),
                safeLimit
        );
    }

    @Override
    public int nextCheckpointVersion(String runId) {
        Integer next = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM graph_checkpoints WHERE run_id = ?",
                Integer.class,
                runId
        );
        return next == null ? 1 : next;
    }

    @Override
    public void saveCheckpoint(CheckpointRecord checkpoint) {
        String stateJson = toJson(checkpoint.stateSnapshot());
        String sql = "INSERT INTO graph_checkpoints (checkpoint_id, run_id, version, step_number, node_name, state_json, created_at) "
                + "VALUES (?, ?, ?, ?, ?, " + jsonParam + ", ?)";
        jdbcTemplate.update(
                sql,
                checkpoint.checkpointId(),
                checkpoint.runId(),
                checkpoint.version(),
                checkpoint.stepNumber(),
                checkpoint.nodeName(),
                stateJson,
                toTimestamp(checkpoint.createdAt())
        );
    }

    @Override
    public List<CheckpointRecord> findCheckpointsByRunId(String runId) {
        return jdbcTemplate.query(
                """
                SELECT checkpoint_id, run_id, version, step_number, node_name, state_json, created_at
                FROM graph_checkpoints
                WHERE run_id = ?
                ORDER BY version ASC, created_at ASC
                """,
                this::mapCheckpoint,
                runId
        );
    }

    @Override
    public Optional<CheckpointRecord> findLatestCheckpoint(String runId) {
        List<CheckpointRecord> list = jdbcTemplate.query(
                """
                SELECT checkpoint_id, run_id, version, step_number, node_name, state_json, created_at
                FROM graph_checkpoints
                WHERE run_id = ?
                ORDER BY version DESC, created_at DESC
                LIMIT 1
                """,
                this::mapCheckpoint,
                runId
        );
        return list.stream().findFirst();
    }

    @Override
    public void saveApproval(ApprovalRequest approval) {
        String argsJson = toJson(approval.arguments());
        String sql = "INSERT INTO approval_requests "
                + "(approval_id, run_id, checkpoint_id, tool_name, arguments_json, risk_level, reason, idempotency_key, status, created_at) "
                + "VALUES (?, ?, ?, ?, " + jsonParam + ", ?, ?, ?, ?, ?)";
        jdbcTemplate.update(
                sql,
                approval.approvalId(),
                approval.runId(),
                approval.checkpointId(),
                approval.toolName(),
                argsJson,
                approval.riskLevel().name(),
                approval.reason(),
                approval.idempotencyKey(),
                approval.status(),
                toTimestamp(approval.createdAt())
        );
    }

    @Override
    public boolean atomicUpdateApprovalStatus(
            String approvalId,
            String expectedStatus,
            String newStatus,
            String reviewer,
            String comment
    ) {
        int updated = jdbcTemplate.update(
                """
                UPDATE approval_requests
                SET status = ?, reviewer = ?, review_comment = ?, resolved_at = CURRENT_TIMESTAMP
                WHERE approval_id = ? AND status = ?
                """,
                newStatus,
                reviewer,
                comment,
                approvalId,
                expectedStatus
        );
        return updated == 1;
    }

    @Override
    public Optional<ApprovalRequest> findApprovalById(String approvalId) {
        List<ApprovalRequest> list = jdbcTemplate.query(
                "SELECT * FROM approval_requests WHERE approval_id = ?",
                this::mapApproval,
                approvalId
        );
        return list.stream().findFirst();
    }

    @Override
    public Optional<ApprovalRequest> findApprovalByIdempotencyKey(String idempotencyKey) {
        List<ApprovalRequest> list = jdbcTemplate.query(
                "SELECT * FROM approval_requests WHERE idempotency_key = ?",
                this::mapApproval,
                idempotencyKey
        );
        return list.stream().findFirst();
    }

    @Override
    public List<ApprovalRequest> listApprovals(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                "SELECT * FROM approval_requests ORDER BY created_at DESC LIMIT ?",
                this::mapApproval,
                safeLimit
        );
    }

    @Override
    public List<ApprovalRequest> listApprovalsByRunId(String runId) {
        return jdbcTemplate.query(
                "SELECT * FROM approval_requests WHERE run_id = ? ORDER BY created_at DESC",
                this::mapApproval,
                runId
        );
    }

    // ===== Transactional Outbox Tasks =====

    @Override
    public void insertOutboxTask(OutboxTask task) {
        String payloadJson = toJson(task.payload());
        String sql = "INSERT INTO agent_outbox_tasks "
                + "(task_id, task_type, run_id, approval_id, payload_json, status, worker_id, lease_until, "
                + "retry_count, max_retries, last_error, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, " + jsonParam + ", ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbcTemplate.update(
                sql,
                task.taskId(),
                task.taskType(),
                task.runId(),
                task.approvalId(),
                payloadJson,
                task.status(),
                task.workerId(),
                task.leaseUntil() == null ? null : toTimestamp(task.leaseUntil()),
                task.retryCount(),
                task.maxRetries(),
                task.lastError(),
                toTimestamp(task.createdAt()),
                toTimestamp(task.updatedAt())
        );
    }

    @Override
    public Optional<OutboxTask> findOutboxTaskByApprovalId(String approvalId) {
        List<OutboxTask> list = jdbcTemplate.query(
                "SELECT * FROM agent_outbox_tasks WHERE approval_id = ?",
                this::mapOutboxTask,
                approvalId
        );
        return list.stream().findFirst();
    }

    @Override
    public List<OutboxTask> findClaimableOutboxTasks(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbcTemplate.query(
                """
                SELECT * FROM agent_outbox_tasks
                WHERE status = 'PENDING'
                   OR (status = 'CLAIMED' AND lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP)
                ORDER BY created_at ASC
                LIMIT ?
                """,
                this::mapOutboxTask,
                safeLimit
        );
    }

    @Override
    public boolean tryClaimOutboxTask(String taskId, String workerId, Instant leaseUntil) {
        int updated = jdbcTemplate.update(
                """
                UPDATE agent_outbox_tasks
                SET status = 'CLAIMED', worker_id = ?, lease_until = ?, updated_at = CURRENT_TIMESTAMP
                WHERE task_id = ?
                  AND (status = 'PENDING'
                       OR (status = 'CLAIMED' AND lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP))
                """,
                workerId,
                toTimestamp(leaseUntil),
                taskId
        );
        return updated == 1;
    }

    @Override
    public boolean renewOutboxLease(String taskId, String workerId, Instant newLeaseUntil) {
        int updated = jdbcTemplate.update(
                """
                UPDATE agent_outbox_tasks
                SET lease_until = ?, updated_at = CURRENT_TIMESTAMP
                WHERE task_id = ? AND status = 'CLAIMED' AND worker_id = ?
                """,
                toTimestamp(newLeaseUntil),
                taskId,
                workerId
        );
        return updated == 1;
    }

    @Override
    public void markOutboxCompleted(String taskId, String workerId) {
        jdbcTemplate.update(
                """
                UPDATE agent_outbox_tasks
                SET status = 'COMPLETED', lease_until = NULL, last_error = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE task_id = ? AND worker_id = ?
                """,
                taskId,
                workerId
        );
    }

    @Override
    public void markOutboxRetryOrFailed(String taskId, String workerId, String errorMessage) {
        jdbcTemplate.update(
                """
                UPDATE agent_outbox_tasks
                SET retry_count = retry_count + 1,
                    status = CASE WHEN retry_count + 1 >= max_retries THEN 'FAILED' ELSE 'PENDING' END,
                    worker_id = CASE WHEN retry_count + 1 >= max_retries THEN worker_id ELSE NULL END,
                    lease_until = NULL,
                    last_error = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE task_id = ? AND worker_id = ?
                """,
                errorMessage,
                taskId,
                workerId
        );
    }

    @Override
    public List<OutboxTask> listRecentOutboxTasks(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                "SELECT * FROM agent_outbox_tasks ORDER BY created_at DESC LIMIT ?",
                this::mapOutboxTask,
                safeLimit
        );
    }

    @Override
    public List<ApprovalRequest> findDecidedApprovalsMissingOutbox(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbcTemplate.query(
                """
                SELECT a.*
                FROM approval_requests a
                JOIN agent_runs r ON r.run_id = a.run_id
                LEFT JOIN agent_outbox_tasks t ON t.approval_id = a.approval_id
                WHERE a.status IN ('APPROVED', 'REJECTED')
                  AND r.status = 'WAITING_APPROVAL'
                  AND t.task_id IS NULL
                ORDER BY a.resolved_at ASC
                LIMIT ?
                """,
                this::mapApproval,
                safeLimit
        );
    }

    // ===== Durable Tool Execution Records =====

    @Override
    public void insertToolExecution(ToolExecutionRecord record) {
        String argsJson = toJson(record.arguments());
        String resultJson = record.result() == null ? null : toJson(record.result());
        String sql = "INSERT INTO tool_execution_records "
                + "(execution_id, run_id, approval_id, action_id, idempotency_key, tool_name, arguments_json, "
                + "status, retry_count, result_json, error_message, reconcile_note, started_at, finished_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, " + jsonParam + ", ?, ?, "
                + (resultJson == null ? "NULL" : jsonParam)
                + ", ?, ?, ?, ?, ?)";
        if (resultJson == null) {
            jdbcTemplate.update(
                    sql,
                    record.executionId(),
                    record.runId(),
                    record.approvalId(),
                    record.actionId(),
                    record.idempotencyKey(),
                    record.toolName(),
                    argsJson,
                    record.status().name(),
                    record.retryCount(),
                    record.errorMessage(),
                    record.reconcileNote(),
                    toTimestamp(record.startedAt()),
                    record.finishedAt() == null ? null : toTimestamp(record.finishedAt()),
                    toTimestamp(record.updatedAt())
            );
        } else {
            jdbcTemplate.update(
                    sql,
                    record.executionId(),
                    record.runId(),
                    record.approvalId(),
                    record.actionId(),
                    record.idempotencyKey(),
                    record.toolName(),
                    argsJson,
                    record.status().name(),
                    record.retryCount(),
                    resultJson,
                    record.errorMessage(),
                    record.reconcileNote(),
                    toTimestamp(record.startedAt()),
                    record.finishedAt() == null ? null : toTimestamp(record.finishedAt()),
                    toTimestamp(record.updatedAt())
            );
        }
    }

    @Override
    public Optional<ToolExecutionRecord> findToolExecutionById(String executionId) {
        List<ToolExecutionRecord> list = jdbcTemplate.query(
                "SELECT * FROM tool_execution_records WHERE execution_id = ?",
                this::mapToolExecution,
                executionId
        );
        return list.stream().findFirst();
    }

    @Override
    public Optional<ToolExecutionRecord> findToolExecutionByIdempotencyKey(String idempotencyKey) {
        List<ToolExecutionRecord> list = jdbcTemplate.query(
                "SELECT * FROM tool_execution_records WHERE idempotency_key = ?",
                this::mapToolExecution,
                idempotencyKey
        );
        return list.stream().findFirst();
    }

    @Override
    public Optional<ToolExecutionRecord> findRecentSuccessfulByActionId(String actionId, Instant since) {
        List<ToolExecutionRecord> list = jdbcTemplate.query(
                """
                SELECT * FROM tool_execution_records
                WHERE action_id = ? AND status = 'SUCCESS' AND updated_at >= ?
                ORDER BY updated_at DESC
                LIMIT 1
                """,
                this::mapToolExecution,
                actionId,
                toTimestamp(since)
        );
        return list.stream().findFirst();
    }

    @Override
    public List<ToolExecutionRecord> findToolExecutionsByRunId(String runId) {
        return jdbcTemplate.query(
                "SELECT * FROM tool_execution_records WHERE run_id = ? ORDER BY started_at ASC",
                this::mapToolExecution,
                runId
        );
    }

    @Override
    public List<ToolExecutionRecord> findToolExecutionsByStatus(ToolExecutionStatus status, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                "SELECT * FROM tool_execution_records WHERE status = ? ORDER BY updated_at DESC LIMIT ?",
                this::mapToolExecution,
                status.name(),
                safeLimit
        );
    }

    @Override
    public boolean transitionToolExecutionStatus(
            String executionId,
            ToolExecutionStatus expectedStatus,
            ToolExecutionStatus newStatus,
            ToolExecutionResult result,
            String errorMessage,
            String reconcileNote,
            boolean incrementRetry
    ) {
        boolean isTerminal = newStatus == ToolExecutionStatus.SUCCESS || newStatus == ToolExecutionStatus.FAILED;
        String resultExpr = result == null ? "result_json" : jsonParam;
        String sql = "UPDATE tool_execution_records SET "
                + "status = ?, "
                + "result_json = " + resultExpr + ", "
                + "error_message = ?, "
                + "reconcile_note = ?, "
                + (incrementRetry ? "retry_count = retry_count + 1, " : "")
                + (isTerminal ? "finished_at = CURRENT_TIMESTAMP, " : "")
                + "updated_at = CURRENT_TIMESTAMP "
                + "WHERE execution_id = ? AND status = ?";
        int updated;
        if (result == null) {
            updated = jdbcTemplate.update(
                    sql,
                    newStatus.name(),
                    errorMessage,
                    reconcileNote,
                    executionId,
                    expectedStatus.name()
            );
        } else {
            updated = jdbcTemplate.update(
                    sql,
                    newStatus.name(),
                    toJson(result),
                    errorMessage,
                    reconcileNote,
                    executionId,
                    expectedStatus.name()
            );
        }
        return updated == 1;
    }

    @Override
    public int markStaleExecutingAsUnknown(Instant staleBefore) {
        return jdbcTemplate.update(
                """
                UPDATE tool_execution_records
                SET status = 'UNKNOWN',
                    reconcile_note = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE status = 'EXECUTING' AND updated_at < ?
                """,
                "检测到进程异常中断，执行结果未知，已转为 UNKNOWN 等待对账",
                toTimestamp(staleBefore)
        );
    }

    @Override
    public boolean touchToolExecutionHeartbeat(String executionId) {
        int updated = jdbcTemplate.update(
                """
                UPDATE tool_execution_records
                SET updated_at = CURRENT_TIMESTAMP
                WHERE execution_id = ? AND status = 'EXECUTING'
                """,
                executionId
        );
        return updated == 1;
    }

    @Override
    public String backendMode() {
        return postgres ? "postgresql" : "h2";
    }

    private CheckpointRecord mapCheckpoint(ResultSet rs, int rowNum) throws SQLException {
        return new CheckpointRecord(
                rs.getString("checkpoint_id"),
                rs.getString("run_id"),
                rs.getInt("version"),
                rs.getInt("step_number"),
                rs.getString("node_name"),
                fromJsonMap(rs.getString("state_json")),
                toInstant(rs.getTimestamp("created_at"))
        );
    }

    private ApprovalRequest mapApproval(ResultSet rs, int rowNum) throws SQLException {
        return new ApprovalRequest(
                rs.getString("approval_id"),
                rs.getString("run_id"),
                rs.getString("checkpoint_id"),
                rs.getString("tool_name"),
                fromJsonMap(rs.getString("arguments_json")),
                ToolRiskLevel.valueOf(rs.getString("risk_level")),
                rs.getString("reason"),
                rs.getString("idempotency_key"),
                rs.getString("status"),
                toInstant(rs.getTimestamp("created_at"))
        );
    }

    private OutboxTask mapOutboxTask(ResultSet rs, int rowNum) throws SQLException {
        Timestamp leaseTs = rs.getTimestamp("lease_until");
        return new OutboxTask(
                rs.getString("task_id"),
                rs.getString("task_type"),
                rs.getString("run_id"),
                rs.getString("approval_id"),
                fromJsonMap(rs.getString("payload_json")),
                rs.getString("status"),
                rs.getString("worker_id"),
                leaseTs == null ? null : leaseTs.toInstant(),
                rs.getInt("retry_count"),
                rs.getInt("max_retries"),
                rs.getString("last_error"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private ToolExecutionRecord mapToolExecution(ResultSet rs, int rowNum) throws SQLException {
        Timestamp finishedTs = rs.getTimestamp("finished_at");
        return new ToolExecutionRecord(
                rs.getString("execution_id"),
                rs.getString("run_id"),
                rs.getString("approval_id"),
                rs.getString("action_id"),
                rs.getString("idempotency_key"),
                rs.getString("tool_name"),
                fromJsonMap(rs.getString("arguments_json")),
                ToolExecutionStatus.valueOf(rs.getString("status")),
                rs.getInt("retry_count"),
                fromJsonResult(rs.getString("result_json")),
                rs.getString("error_message"),
                rs.getString("reconcile_note"),
                toInstant(rs.getTimestamp("started_at")),
                finishedTs == null ? null : finishedTs.toInstant(),
                toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize JSON column", ex);
        }
    }

    private Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            log.warn("Failed to deserialize JSON column: {}", ex.getMessage());
            return Map.of();
        }
    }

    private ToolExecutionResult fromJsonResult(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, ToolExecutionResult.class);
        } catch (Exception ex) {
            log.warn("Failed to deserialize ToolExecutionResult JSON: {}", ex.getMessage());
            return null;
        }
    }

    private Timestamp toTimestamp(Instant instant) {
        return Timestamp.from(instant == null ? Instant.now() : instant);
    }

    private Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.now() : ts.toInstant();
    }
}
