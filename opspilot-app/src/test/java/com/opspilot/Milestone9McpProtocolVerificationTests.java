package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.mcp.server.McpOpsToolBridge;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone9McpProtocolVerificationTests {

    private static final String MCP_ACCEPT = "application/json, text/event-stream";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void mcpInitializeReturnsServerInfoAndToolCapability() throws Exception {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "method": "initialize",
                  "params": {
                    "protocolVersion": "2025-03-26",
                    "capabilities": {},
                    "clientInfo": {"name": "junit-mcp-client", "version": "1.0.0"}
                  }
                }
                """;
        MvcResult res = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = parseMcpJson(res.getResponse().getContentAsString());
        assertThat(root.path("result").path("serverInfo").path("name").asText())
                .isEqualTo("opspilot-mcp-server");
        assertThat(root.path("result").path("capabilities").has("tools")).isTrue();
    }

    @Test
    void mcpToolsListExposesAll15ReadOnlyToolsAndBlocksHighRiskWrites() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """;
        MvcResult res = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", MCP_ACCEPT)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode tools = parseMcpJson(res.getResponse().getContentAsString())
                .path("result").path("tools");
        assertThat(tools.isArray()).isTrue();
        Set<String> names = new HashSet<>();
        for (JsonNode t : tools) {
            names.add(t.path("name").asText());
        }
        assertThat(names).containsAll(McpOpsToolBridge.EXPOSED_MCP_TOOLS);
        assertThat(names).hasSize(15);
        assertThat(names).doesNotContain("kill_slow_query", "evict_cache_key", "rollback_deployment");
    }

    @Test
    void mcpToolsCallExecutesJvmGcStatsTool() throws Exception {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "id": 3,
                  "method": "tools/call",
                  "params": {
                    "name": "query_jvm_gc_stats",
                    "arguments": {}
                  }
                }
                """;
        MvcResult res = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", MCP_ACCEPT)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode result = parseMcpJson(res.getResponse().getContentAsString()).path("result");
        assertThat(result.path("isError").asBoolean(false)).isFalse();
        assertThat(result.path("content").toString()).contains("query_jvm_gc_stats");
    }

    @Test
    void mcpStatusEndpointMatchesExposedTools() throws Exception {
        mockMvc.perform(get("/api/mcp/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.protocol").value("STATELESS"))
                .andExpect(jsonPath("$.endpoint").value("/mcp"))
                .andExpect(jsonPath("$.exposedToolCount").value(15));
    }

    @Test
    void tryItEndpointAllowsReadOnlyAndBlocksHighRiskWrites() throws Exception {
        mockMvc.perform(post("/api/tools/query_metrics/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"incidentId\":\"INC-001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.toolName").value("query_metrics"));

        mockMvc.perform(post("/api/tools/kill_slow_query/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"queryThreadId\":\"12345\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }

    private JsonNode parseMcpJson(String raw) throws Exception {
        if (raw.contains("data:")) {
            String[] lines = raw.split("\\R");
            for (int i = lines.length - 1; i >= 0; i--) {
                if (lines[i].startsWith("data:")) {
                    String payload = lines[i].substring(5).trim();
                    if (!payload.isEmpty()) {
                        return objectMapper.readTree(payload);
                    }
                }
            }
        }
        return objectMapper.readTree(raw);
    }
}
