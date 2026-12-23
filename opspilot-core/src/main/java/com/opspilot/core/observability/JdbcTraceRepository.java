package com.opspilot.core.observability;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.AgentTrace;
import com.opspilot.common.model.TraceSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Dual-mode JDBC trace repository supporting PostgreSQL 17 (JSONB) and H2 (CLOB).
 */
@Repository
public class JdbcTraceRepository implements TraceRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcTraceRepository.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final boolean postgres;
    private final String jsonParam;

    public JdbcTraceRepository(DataSource dataSource, JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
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

    @Override
    public void upsertTrace(AgentTrace trace) {
        int updated = jdbcTemplate.update(
                """
                UPDATE agent_traces
                SET total_latency_ms = ?, ttft_ms = ?, prompt_tokens = ?,
                    completion_tokens = ?, estimated_cost_usd = ?
                WHERE trace_id = ?
                """,
                trace.totalLatencyMs(),
                trace.ttftMs(),
                trace.promptTokens(),
                trace.completionTokens(),
                trace.estimatedCostUsd(),
                trace.traceId()
        );
        if (updated == 0) {
            jdbcTemplate.update(
                    """
                    INSERT INTO agent_traces
                        (trace_id, run_id, total_latency_ms, ttft_ms, prompt_tokens, completion_tokens, estimated_cost_usd, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    trace.traceId(),
                    trace.runId(),
                    trace.totalLatencyMs(),
                    trace.ttftMs(),
                    trace.promptTokens(),
                    trace.completionTokens(),
                    trace.estimatedCostUsd(),
                    Timestamp.from(trace.createdAt() == null ? Instant.now() : trace.createdAt())
            );
        }
    }

    @Override
    public void saveSpan(TraceSpan span) {
        String metaJson = toJson(span.metadata() == null ? Map.of() : span.metadata());
        String sql = "INSERT INTO agent_spans "
                + "(span_id, trace_id, parent_span_id, span_type, name, status, latency_ms, "
                + "prompt_tokens, completion_tokens, input_json, output_json, error_message, started_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, " + jsonParam + ", " + jsonParam + ", ?, ?)";
        jdbcTemplate.update(
                sql,
                span.spanId(),
                span.traceId(),
                span.parentSpanId(),
                span.spanType(),
                span.name(),
                span.status(),
                span.latencyMs(),
                span.promptTokens(),
                span.completionTokens(),
                metaJson,
                postgres ? "{}" : "{}",
                span.errorMessage(),
                Timestamp.from(span.startedAt() == null ? Instant.now() : span.startedAt())
        );
    }

    @Override
    public Optional<AgentTrace> findTraceByRunId(String runId) {
        List<AgentTrace> traces = jdbcTemplate.query(
                "SELECT * FROM agent_traces WHERE run_id = ? ORDER BY created_at DESC LIMIT 1",
                (rs, rowNum) -> {
                    String traceId = rs.getString("trace_id");
                    List<TraceSpan> spans = jdbcTemplate.query(
                            "SELECT * FROM agent_spans WHERE trace_id = ? ORDER BY started_at ASC",
                            this::mapSpan,
                            traceId
                    );
                    return mapTrace(rs, spans);
                },
                runId
        );
        return traces.stream().findFirst();
    }

    @Override
    public List<AgentTrace> listRecentTraces(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbcTemplate.query(
                "SELECT * FROM agent_traces ORDER BY created_at DESC LIMIT ?",
                (rs, rowNum) -> mapTrace(rs, List.of()),
                safeLimit
        );
    }

    @Override
    public String backendMode() {
        return postgres ? "postgresql" : "h2";
    }

    private AgentTrace mapTrace(ResultSet rs, List<TraceSpan> spans) throws SQLException {
        BigDecimal cost = rs.getBigDecimal("estimated_cost_usd");
        return new AgentTrace(
                rs.getString("trace_id"),
                rs.getString("run_id"),
                rs.getLong("total_latency_ms"),
                rs.getLong("ttft_ms"),
                rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"),
                cost == null ? BigDecimal.ZERO : cost,
                spans,
                toInstant(rs.getTimestamp("created_at"))
        );
    }

    private TraceSpan mapSpan(ResultSet rs, int rowNum) throws SQLException {
        return new TraceSpan(
                rs.getString("span_id"),
                rs.getString("trace_id"),
                rs.getString("parent_span_id"),
                rs.getString("span_type"),
                rs.getString("name"),
                rs.getString("status"),
                rs.getLong("latency_ms"),
                rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"),
                fromJsonMap(rs.getString("input_json")),
                rs.getString("error_message"),
                toInstant(rs.getTimestamp("started_at"))
        );
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            log.debug("Failed to parse span json: {}", ex.getMessage());
            return Map.of();
        }
    }

    private Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.now() : ts.toInstant();
    }
}
