package com.opspilot.core.observability;

import com.opspilot.common.model.AgentTrace;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.TraceSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records structured Agent execution traces, per-span latencies (TOOL_ROUTER, MEMORY_RECALL,
 * LLM, TOOL, GUARDRAIL), TTFT, and estimated USD cost ($0.00014/1K prompt + $0.00028/1K completion).
 */
@Service
public class AgentTraceService {

    private static final Logger log = LoggerFactory.getLogger(AgentTraceService.class);
    private static final BigDecimal PROMPT_RATE_PER_1K = new BigDecimal("0.00014");
    private static final BigDecimal COMPLETION_RATE_PER_1K = new BigDecimal("0.00028");
    private static final BigDecimal ONE_THOUSAND = new BigDecimal("1000");

    private final TraceRepository repository;
    private final Map<String, ActiveTrace> activeTraces = new ConcurrentHashMap<>();

    public AgentTraceService(TraceRepository repository) {
        this.repository = repository;
    }

    public String startTrace(String runId) {
        String traceId = "tr-" + UUID.randomUUID().toString().substring(0, 12);
        Instant now = Instant.now();
        ActiveTrace active = new ActiveTrace(traceId, runId, System.currentTimeMillis(), now);
        activeTraces.put(runId, active);
        try {
            repository.upsertTrace(new AgentTrace(
                    traceId, runId, 0L, 0L, 0, 0, BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP), List.of(), now
            ));
        } catch (Exception ex) {
            log.warn("Failed to create trace for runId={}: {}", runId, ex.getMessage());
        }
        return traceId;
    }

    public void recordSpan(
            String runId,
            String spanType,
            String name,
            String status,
            long latencyMs,
            int promptTokens,
            int completionTokens,
            Map<String, Object> metadata,
            String errorMessage
    ) {
        ActiveTrace active = activeTraces.computeIfAbsent(runId, id -> {
            String trId = repository.findTraceByRunId(id)
                    .map(AgentTrace::traceId)
                    .orElseGet(() -> startTrace(id));
            return new ActiveTrace(trId, id, System.currentTimeMillis(), Instant.now());
        });

        if ("LLM".equals(spanType) && active.ttftMs == null) {
            active.ttftMs = Math.max(1L, latencyMs);
        }

        TraceSpan span = new TraceSpan(
                "sp-" + UUID.randomUUID().toString().substring(0, 12),
                active.traceId,
                null,
                spanType,
                name,
                status,
                Math.max(0L, latencyMs),
                promptTokens,
                completionTokens,
                metadata == null ? Map.of() : metadata,
                errorMessage,
                Instant.now()
        );
        try {
            repository.saveSpan(span);
        } catch (Exception ex) {
            log.warn("Failed to persist span {} for runId={}: {}", name, runId, ex.getMessage());
        }
    }

    public void updateTraceTotals(GraphState state) {
        String runId = state.getRunId();
        ActiveTrace active = activeTraces.get(runId);
        String traceId;
        long totalLatencyMs;
        long ttftMs;
        Instant createdAt;

        if (active != null) {
            traceId = active.traceId;
            totalLatencyMs = Math.max(1L, System.currentTimeMillis() - active.startMillis);
            ttftMs = active.ttftMs == null ? 0L : active.ttftMs;
            createdAt = active.createdAt;
        } else {
            Optional<AgentTrace> existing = repository.findTraceByRunId(runId);
            if (existing.isEmpty()) {
                return;
            }
            traceId = existing.get().traceId();
            totalLatencyMs = Math.max(1L, existing.get().totalLatencyMs());
            ttftMs = existing.get().ttftMs();
            createdAt = existing.get().createdAt();
        }

        BigDecimal cost = estimateCost(state.getPromptTokens(), state.getCompletionTokens());
        try {
            repository.upsertTrace(new AgentTrace(
                    traceId,
                    runId,
                    totalLatencyMs,
                    ttftMs,
                    state.getPromptTokens(),
                    state.getCompletionTokens(),
                    cost,
                    List.of(),
                    createdAt
            ));
        } catch (Exception ex) {
            log.warn("Failed to update trace totals for runId={}: {}", runId, ex.getMessage());
        }
    }

    public Optional<AgentTrace> findTraceByRunId(String runId) {
        return repository.findTraceByRunId(runId);
    }

    public List<AgentTrace> listRecentTraces(int limit) {
        return repository.listRecentTraces(limit);
    }

    public static BigDecimal estimateCost(int promptTokens, int completionTokens) {
        BigDecimal promptCost = BigDecimal.valueOf(Math.max(0, promptTokens))
                .divide(ONE_THOUSAND, 8, RoundingMode.HALF_UP)
                .multiply(PROMPT_RATE_PER_1K);
        BigDecimal completionCost = BigDecimal.valueOf(Math.max(0, completionTokens))
                .divide(ONE_THOUSAND, 8, RoundingMode.HALF_UP)
                .multiply(COMPLETION_RATE_PER_1K);
        return promptCost.add(completionCost).setScale(6, RoundingMode.HALF_UP);
    }

    private static final class ActiveTrace {
        final String traceId;
        final String runId;
        final long startMillis;
        final Instant createdAt;
        volatile Long ttftMs;

        ActiveTrace(String traceId, String runId, long startMillis, Instant createdAt) {
            this.traceId = traceId;
            this.runId = runId;
            this.startMillis = startMillis;
            this.createdAt = createdAt;
        }
    }
}
