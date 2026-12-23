package com.opspilot.mcp.tool;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Central registry holding all 52 enterprise ops tools exposed through OpsPilot MCP Server.
 */
@Component
public class OpsToolRegistry {

    private final Map<String, OpsTool> tools = new LinkedHashMap<>();

    public OpsToolRegistry(SimulatedIncidentStore incidentStore) {
        for (OpsTool tool : OpsToolCatalogFactory.createAll(incidentStore)) {
            register(tool);
        }
    }

    public void register(OpsTool tool) {
        tools.put(tool.descriptor().name(), tool);
    }

    public Optional<OpsTool> findByName(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public Collection<ToolDescriptor> listDescriptors() {
        return tools.values().stream().map(OpsTool::descriptor).toList();
    }

    public Collection<OpsTool> listAll() {
        return tools.values();
    }

    public int size() {
        return tools.size();
    }
}
