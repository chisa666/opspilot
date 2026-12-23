package com.opspilot;

import com.opspilot.core.llm.DynamicByokLlmClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone7ByokAndPublicSafetyTests {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void normalizeChatCompletionsUrlHandlesAllCommonFormats() {
        assertThat(DynamicByokLlmClient.normalizeChatCompletionsUrl("https://api.deepseek.com"))
                .isEqualTo("https://api.deepseek.com/v1/chat/completions");
        assertThat(DynamicByokLlmClient.normalizeChatCompletionsUrl("https://api.deepseek.com/"))
                .isEqualTo("https://api.deepseek.com/v1/chat/completions");
        assertThat(DynamicByokLlmClient.normalizeChatCompletionsUrl("https://api.openai.com/v1"))
                .isEqualTo("https://api.openai.com/v1/chat/completions");
        assertThat(DynamicByokLlmClient.normalizeChatCompletionsUrl("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"))
                .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
    }

    @Test
    void ssrfGuardBlocksInternalHostsInPublicDemoMode() {
        assertThatThrownBy(() -> DynamicByokLlmClient.validateUrl("http://localhost:11434/v1/chat/completions", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SSRF");
        assertThatThrownBy(() -> DynamicByokLlmClient.validateUrl("http://127.0.0.1:8080/v1/chat/completions", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicByokLlmClient.validateUrl("http://169.254.169.254/latest/meta-data", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicByokLlmClient.validateUrl("http://192.168.1.10/v1/chat/completions", true))
                .isInstanceOf(IllegalArgumentException.class);

        // Public HTTPS endpoint allowed
        DynamicByokLlmClient.validateUrl("https://api.deepseek.com/v1/chat/completions", true);
    }

    @Test
    void byokApiKeyIsNeverPersistedToGraphStateOrCheckpoints() throws Exception {
        String fakeSecret = "sk-super-secret-byok-token-9999";
        MvcResult start = mockMvc.perform(post("/api/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-LLM-Base-Url", "http://127.0.0.1:1/invalid")
                        .header("X-LLM-Api-Key", fakeSecret)
                        .header("X-LLM-Model", "test-byok-model")
                        .content("""
                                {"incidentId":"INC-001"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.llmMode").value("byok(test-byok-model)"))
                .andReturn();

        String body = start.getResponse().getContentAsString();
        assertThat(body).doesNotContain(fakeSecret);

        String runId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("runId").asText();
        Thread.sleep(300);

        String stateJson = mockMvc.perform(get("/api/runs/" + runId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(stateJson).doesNotContain(fakeSecret);

        String cpJson = mockMvc.perform(get("/api/runs/" + runId + "/checkpoints"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(cpJson).doesNotContain(fakeSecret);
    }
}
