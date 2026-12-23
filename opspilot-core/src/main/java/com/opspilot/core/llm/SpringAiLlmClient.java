package com.opspilot.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Real OpenAI-compatible LLM adapter powered by Spring AI ChatModel.
 * Works with DeepSeek, Qwen DashScope OpenAI-compat endpoint, OpenAI, etc.
 */
@Component
@ConditionalOnProperty(name = "opspilot.llm.mode", havingValue = "openai")
public class SpringAiLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(SpringAiLlmClient.class);

    private final ChatModel chatModel;
    private final ObjectMapper objectMapper;

    public SpringAiLlmClient(ChatModel chatModel, ObjectMapper objectMapper) {
        this.chatModel = chatModel;
        this.objectMapper = objectMapper;
    }

    @Override
    public LlmResponse planNext(GraphState state, List<ToolDescriptor> availableTools) {
        String toolCatalog = availableTools.stream()
                .map(t -> "- " + t.name() + " [" + t.riskLevel() + "]: " + t.description() + " params=" + t.parameters())
                .collect(Collectors.joining("\n"));

        String observations = state.getToolObservations().stream()
                .map(o -> o.toolName() + " => success=" + o.success() + ", summary=" + o.summary() + ", data=" + o.data())
                .collect(Collectors.joining("\n"));

        String promptText = """
                你是企业级微服务故障排查专家 OpsPilot。请严格输出合法 JSON（不要 markdown 代码块）。
                告警信息：%s
                incidentId：%s
                service：%s

                可用工具列表：
                %s

                已收集的工具观察结果：
                %s

                输出格式二选一：
                1) 继续调用工具：
                {"thought":"推理过程","finalAnswer":false,"toolName":"工具名","toolArgs":{"incidentId":"...","service":"..."}}
                2) 输出最终诊断报告：
                {"thought":"推理总结","finalAnswer":true,"content":"Markdown格式的根因诊断报告与应急处置建议"}
                """.formatted(
                state.getAlertMessage(),
                state.getIncidentId() == null ? "" : state.getIncidentId(),
                state.getServiceName() == null ? "" : state.getServiceName(),
                toolCatalog,
                observations.isEmpty() ? "(暂无)" : observations
        );

        ChatResponse response = chatModel.call(new Prompt(promptText));
        String raw = response.getResult().getOutput().getText();
        int promptTokens = 0;
        int completionTokens = 0;
        if (response.getMetadata() != null && response.getMetadata().getUsage() != null) {
            promptTokens = safeInt(response.getMetadata().getUsage().getPromptTokens());
            completionTokens = safeInt(response.getMetadata().getUsage().getCompletionTokens());
        }

        return parseResponse(raw, promptTokens, completionTokens);
    }

    private LlmResponse parseResponse(String raw, int promptTokens, int completionTokens) {
        String cleaned = stripCodeFences(raw);
        try {
            JsonNode node = objectMapper.readTree(cleaned);
            String thought = node.path("thought").asText("分析当前告警证据...");
            boolean finalAnswer = node.path("finalAnswer").asBoolean(false);
            if (finalAnswer) {
                return LlmResponse.answer(thought, node.path("content").asText(cleaned), promptTokens, completionTokens);
            }
            String toolName = node.path("toolName").asText("");
            Map<String, Object> args = new LinkedHashMap<>();
            JsonNode argsNode = node.path("toolArgs");
            if (argsNode.isObject()) {
                argsNode.fields().forEachRemaining(e -> args.put(e.getKey(), jsonValue(e.getValue())));
            }
            return LlmResponse.toolCall(thought, toolName, args, promptTokens, completionTokens);
        } catch (Exception ex) {
            log.warn("Failed to parse LLM JSON output, falling back to final answer. raw={}", raw, ex);
            return LlmResponse.answer("LLM 输出非标准 JSON，直接返回内容。", raw, promptTokens, completionTokens);
        }
    }

    private String stripCodeFences(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            int lastFence = trimmed.lastIndexOf("```");
            if (lastFence >= 0) {
                trimmed = trimmed.substring(0, lastFence);
            }
        }
        return trimmed.trim();
    }

    private Object jsonValue(JsonNode value) {
        if (value.isInt() || value.isLong()) {
            return value.asLong();
        }
        if (value.isDouble() || value.isFloat()) {
            return value.asDouble();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        return value.asText();
    }

    private int safeInt(Number n) {
        return n == null ? 0 : n.intValue();
    }

    @Override
    public String mode() {
        return "openai";
    }
}
