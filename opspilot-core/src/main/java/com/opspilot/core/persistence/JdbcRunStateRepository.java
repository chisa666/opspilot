package com.opspilot.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.ApprovalRequest;
import com.opspilot.common.model.CheckpointRecord;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.RunStatus;
import com.opspilot.common.model.RunSummary;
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
    public void saveCheckpoint(CheckpointRecord checkpoint) {
        String stateJson = toJson(checkpoint.stateSnapshot());
        String sql = "INSERT INTO graph_checkpoints (checkpoint_id, run_id, step_number, node_name, state_json, created_at) "
                + "VALUES (?, ?, ?, ?, " + jsonParam + ", ?)";
        jdbcTemplate.update(
                sql,
                checkpoint.checkpointId(),
                checkpoint.runId(),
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
                SELECT checkpoint_id, run_id, step_number, node_name, state_json, created_at
                FROM graph_checkpoints
                WHERE run_id = ?
                ORDER BY step_number ASC, created_at ASC
                """,
                this::mapCheckpoint,
                runId
        );
    }

    @Override
    public Optional<CheckpointRecord> findLatestCheckpoint(String runId) {
        List<CheckpointRecord> list = jdbcTemplate.query(
                """
                SELECT checkpoint_id, run_id, step_number, node_name, state_json, created_at
                FROM graph_checkpoints
                WHERE run_id = ?
                ORDER BY created_at DESC, step_number DESC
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

    @Override
    public String backendMode() {
        return postgres ? "postgresql" : "h2";
    }

    private CheckpointRecord mapCheckpoint(ResultSet rs, int rowNum) throws SQLException {
        return new CheckpointRecord(
                rs.getString("checkpoint_id"),
                rs.getString("run_id"),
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

    private Timestamp toTimestamp(Instant instant) {
        return Timestamp.from(instant == null ? Instant.now() : instant);
    }

    private Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.now() : ts.toInstant();
    }
}
