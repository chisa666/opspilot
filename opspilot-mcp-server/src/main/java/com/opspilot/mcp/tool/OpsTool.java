package com.opspilot.mcp.tool;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;

import java.util.Map;

/**
 * Executable enterprise operations tool backed by simulated telemetry or real integrations.
 */
public interface OpsTool {
    ToolDescriptor descriptor();

    ToolExecutionResult execute(String callId, Map<String, Object> arguments);
}
