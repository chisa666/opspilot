package com.opspilot.common.model;

import java.util.List;
import java.util.Map;

/**
 * Deterministic simulated microservice incident scenario used for demos and benchmarks.
 */
public record IncidentScenario(
        String incidentId,
        String serviceName,
        String severity,
        String title,
        String alertMessage,
        Map<String, Object> metrics,
        List<String> errorLogs,
        List<Map<String, String>> deployments,
        List<Map<String, Object>> slowSqls,
        String expectedRootCause,
        String expectedRemediationTool,
        Map<String, Object> expectedRemediationArgs
) {
}
