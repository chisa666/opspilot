package com.opspilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.core.live.LiveOpsToolRegistrar;
import com.opspilot.core.llm.LlmResponse;
import com.opspilot.core.llm.SpringAiLlmClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone6LiveModeTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void parseResponseStripsThinkBlocksAndCodeFences() {
        String raw = """
                <think>
                Let me inspect pg_stat_activity first to get the slow query PID.
                </think>
                ```json
                {"thought":"查询 PostgreSQL 慢查询","finalAnswer":false,"toolName":"query_slow_sql","toolArgs":{"service":"postgres"}}
                ```
                """;
        LlmResponse resp = SpringAiLlmClient.parseResponse(objectMapper, raw, 100, 30);
        assertThat(resp.finalAnswer()).isFalse();
        assertThat(resp.toolName()).isEqualTo("query_slow_sql");
        assertThat(resp.toolArgs()).containsEntry("service", "postgres");

        String finalRaw = "<think>done</think> Here is result: {\"thought\":\"完成\",\"finalAnswer\":true,\"content\":\"## 报告\"}";
        LlmResponse fin = SpringAiLlmClient.parseResponse(objectMapper, finalRaw, 120, 40);
        assertThat(fin.finalAnswer()).isTrue();
        assertThat(fin.content()).isEqualTo("## 报告");

        String loneCloseRaw = "Thinking about pid 561... {\"fake\":\"ignore\"} </think>\n{\"thought\":\"查杀\",\"finalAnswer\":false,\"toolName\":\"kill_slow_query\",\"toolArgs\":{\"service\":\"postgres\",\"queryThreadId\":561}}";
        LlmResponse lone = SpringAiLlmClient.parseResponse(objectMapper, loneCloseRaw, 80, 25);
        assertThat(lone.finalAnswer()).isFalse();
        assertThat(lone.toolName()).isEqualTo("kill_slow_query");
        assertThat(lone.toolArgs()).containsEntry("queryThreadId", 561L);
    }

    @Test
    void alertmanagerWebhookStartsDiagnosisRun() throws Exception {
        mockMvc.perform(post("/api/alerts/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "firing",
                                  "alerts": [{
                                    "status": "firing",
                                    "labels": {"alertname": "PostgresSlowQuery", "severity": "critical", "service": "postgres"},
                                    "annotations": {"description": "检测到慢查询阻塞连接池"}
                                  }]
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.alertName").value("PostgresSlowQuery"))
                .andExpect(jsonPath("$.service").value("postgres"))
                .andExpect(jsonPath("$.runId").exists());
    }

    @Test
    void targetsEndpointReturnsConfiguredMetadata() throws Exception {
        mockMvc.perform(get("/api/targets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.telemetryMode").value("simulated"))
                .andExpect(jsonPath("$.monitoredContainers.length()").value(2));
    }

    @Test
    void readOnlySqlValidatorBlocksDestructiveQueries() {
        assertThat(LiveOpsToolRegistrar.validateReadOnlySelect("SELECT * FROM agent_runs")).isNull();
        assertThat(LiveOpsToolRegistrar.validateReadOnlySelect("DROP TABLE agent_runs")).isNotNull();
        assertThat(LiveOpsToolRegistrar.validateReadOnlySelect("SELECT 1; DELETE FROM agent_runs")).isNotNull();
    }
}
