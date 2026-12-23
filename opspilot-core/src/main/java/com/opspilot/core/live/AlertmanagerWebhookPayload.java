package com.opspilot.core.live;

import java.util.List;
import java.util.Map;

/**
 * Standard Prometheus Alertmanager / Grafana webhook payload subset.
 */
public record AlertmanagerWebhookPayload(
        String status,
        List<AlertItem> alerts,
        Map<String, String> commonLabels,
        Map<String, String> commonAnnotations
) {
    public record AlertItem(
            String status,
            Map<String, String> labels,
            Map<String, String> annotations
    ) {
    }
}
