package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OpsPilotApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void healthEndpointReturnsUpAndMockMode() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.llmMode").value("mock"))
                .andExpect(jsonPath("$.sandboxMode").value("local-mock"))
                .andExpect(jsonPath("$.lockBackend").value("in-memory"))
                .andExpect(jsonPath("$.toolCount").value(52))
                .andExpect(jsonPath("$.virtualThreadsEnabled").value(true));
    }

    @Test
    void scenariosAnd52ToolsAreRegistered() throws Exception {
        mockMvc.perform(get("/api/scenarios"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5));

        mockMvc.perform(get("/api/tools"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(52));
    }

    @Test
    void endToEndDiagnosisWithHitlApprovalCompletesForInc001() throws Exception {
        MvcResult startResult = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidentId":"INC-001"}
                                """))
                .andExpect(status().isAccepted())
                .andReturn();

        String runId = objectMapper.readTree(startResult.getResponse().getContentAsString())
                .get("runId").asText();

        JsonNode pausedState = waitForStatus(runId, "WAITING_APPROVAL");
        assertThat(pausedState.get("status").asText()).isEqualTo("WAITING_APPROVAL");
        String approvalId = pausedState.get("pendingApproval").get("approvalId").asText();
        assertThat(pausedState.get("pendingApproval").get("toolName").asText()).isEqualTo("rollback_release");

        mockMvc.perform(post("/api/approvals/" + approvalId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"reviewer":"sre-alice","comment":"verified safe rollback"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        JsonNode doneState = waitForStatus(runId, "COMPLETED");
        assertThat(doneState.get("status").asText()).isEqualTo("COMPLETED");
        String finalReport = doneState.get("finalReport").asText();
        assertThat(finalReport).contains("v2.4.1");
        assertThat(finalReport).contains("HikariCP");
        assertThat(finalReport).contains("rollback_release");
    }

    private JsonNode waitForStatus(String runId, String expected) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode state = null;
        while (Instant.now().isBefore(deadline)) {
            MvcResult res = mockMvc.perform(get("/api/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn();
            state = objectMapper.readTree(res.getResponse().getContentAsString());
            String status = state.get("status").asText();
            if (expected.equals(status) || "FAILED".equals(status)) {
                return state;
            }
            Thread.sleep(50);
        }
        return state;
    }
}
