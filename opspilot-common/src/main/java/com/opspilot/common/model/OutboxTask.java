package com.opspilot.common.model;

import java.time.Instant;
import java.util.Map;

/**
 * Durable Transactional Outbox task guaranteeing that approved/rejected HITL decisions
 * are reliably resumed and executed even if the JVM crashes immediately after DB commit.
 */
public record OutboxTask(
        String taskId,
        String taskType,
        String runId,
        String approvalId,
        Map<String, Object> payload,
        String status,
        String workerId,
        Instant leaseUntil,
        int retryCount,
        int maxRetries,
        String lastError,
        Instant createdAt,
        Instant updatedAt
) {
}
