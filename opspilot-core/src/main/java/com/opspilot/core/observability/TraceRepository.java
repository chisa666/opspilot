package com.opspilot.core.observability;

import com.opspilot.common.model.AgentTrace;
import com.opspilot.common.model.TraceSpan;

import java.util.List;
import java.util.Optional;

/**
 * Persistence contract for Agent execution traces and spans.
 */
public interface TraceRepository {

    void upsertTrace(AgentTrace trace);

    void saveSpan(TraceSpan span);

    Optional<AgentTrace> findTraceByRunId(String runId);

    List<AgentTrace> listRecentTraces(int limit);

    String backendMode();
}
