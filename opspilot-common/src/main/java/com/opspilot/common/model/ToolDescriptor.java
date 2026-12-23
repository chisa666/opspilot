package com.opspilot.common.model;

import java.util.List;
import java.util.Map;

/**
 * Metadata describing an enterprise operations tool exposed through MCP.
 */
public record ToolDescriptor(
        String name,
        String category,
        String description,
        ToolRiskLevel riskLevel,
        Map<String, String> parameters,
        List<String> tags
) {
}
