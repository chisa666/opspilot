package com.opspilot.eval.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.eval.model.EvalSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Dual-mode JDBC repository persisting automated Eval benchmark summaries into eval_runs.
 */
@Repository
public class JdbcEvalRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcEvalRepository.class);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final boolean postgres;
    private final String jsonParam;

    public JdbcEvalRepository(DataSource dataSource, JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.postgres = detectPostgres(dataSource);
        this.jsonParam = this.postgres ? "CAST(? AS jsonb)" : "?";
    }

    private boolean detectPostgres(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            String name = conn.getMetaData().getDatabaseProductName();
            return name != null && name.toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            return false;
        }
    }

    public void save(EvalSummary summary) {
        String json;
        try {
            json = objectMapper.writeValueAsString(summary);
        } catch (Exception ex) {
            json = "{}";
        }
        String sql = "INSERT INTO eval_runs "
                + "(eval_id, suite_name, mode_tag, total_cases, passed_cases, "
                + "tool_precision, tool_recall, avg_tokens, avg_latency_ms, summary_json, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, " + jsonParam + ", ?)";
        try {
            jdbcTemplate.update(
                    sql,
                    summary.evalId(),
                    summary.suiteName(),
                    summary.modeTag(),
                    summary.totalCases(),
                    summary.passedCases(),
                    summary.avgToolPrecision(),
                    summary.avgToolRecall(),
                    summary.avgTokens(),
                    summary.avgLatencyMs(),
                    json,
                    Timestamp.from(summary.createdAt() == null ? Instant.now() : summary.createdAt())
            );
        } catch (Exception ex) {
            log.warn("Failed to persist eval summary {}: {}", summary.evalId(), ex.getMessage());
        }
    }

    public List<Map<String, Object>> listRecent(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return jdbcTemplate.queryForList(
                """
                SELECT eval_id, suite_name, mode_tag, total_cases, passed_cases,
                       tool_precision, tool_recall, avg_tokens, avg_latency_ms, created_at
                FROM eval_runs
                ORDER BY created_at DESC
                LIMIT ?
                """,
                safeLimit
        );
    }
}
