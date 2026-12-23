package com.opspilot.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.IncidentMemory;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.core.context.ContextCompressor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Real OpenAI-compatible LLM adapter powered by Spring AI ChatModel.
 * Works with local Ollama (qwen3:4b), DeepSeek, Qwen DashScope OpenAI-compat, OpenAI, etc.
 * Includes ContextCompressor windowing, pgvector memory injection, <think> stripping,
 * and balanced-JSON extraction for reliable multi-turn tool calling.
 */
@Component
@ConditionalOnProperty(name = "opspilot.llm.mode", havingValue = "openai")
public class SpringAiLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(SpringAiLlmClient.class);

    private final ChatModel chatModel;
    private final ObjectMapper objectMapper;
    private final ContextCompressor contextCompressor;
    private final boolean disableThinking;
    private final String modelName;

    public SpringAiLlmClient(
            ChatModel chatModel,
            ObjectMapper objectMapper,
            ContextCompressor contextCompressor,
            @Value("${opspilot.llm.disable-thinking:true}") boolean disableThinking,
            @Value("${spring.ai.openai.chat.options.model:unknown}") String modelName
    ) {
        this.chatModel = chatModel;
        this.objectMapper = objectMapper;
        this.contextCompressor = contextCompressor;
        this.disableThinking = disableThinking;
        this.modelName = modelName;
    }

    @Override
    public LlmResponse planNext(GraphState state, List<ToolDescriptor> availableTools) {
        String promptText = buildPromptText(state, availableTools, contextCompressor, disableThinking);
        ChatResponse response = chatModel.call(new Prompt(promptText));
        String raw = response.getResult().getOutput().getText();
        int promptTokens = 0;
        int completionTokens = 0;
        if (response.getMetadata() != null && response.getMetadata().getUsage() != null) {
            promptTokens = safeInt(response.getMetadata().getUsage().getPromptTokens());
            completionTokens = safeInt(response.getMetadata().getUsage().getCompletionTokens());
        }

        return parseResponse(objectMapper, raw, promptTokens, completionTokens);
    }

    public static String buildPromptText(
            GraphState state,
            List<ToolDescriptor> availableTools,
            ContextCompressor contextCompressor,
            boolean disableThinking
    ) {
        String toolCatalog = availableTools.stream()
                .map(t -> "- " + t.name() + " [" + t.riskLevel() + "]: " + t.description() + " params=" + t.parameters())
                .collect(Collectors.joining("\n"));

        String memoryBlock = state.getRecalledMemories().isEmpty()
                ? "(无相关历史复盘)"
                : state.getRecalledMemories().stream()
                .map(IncidentMemory::content)
                .collect(Collectors.joining("\n- ", "- ", ""));

        ContextCompressor.WindowedContext win =
                contextCompressor.buildWorkingContext(state.getToolObservations(), ContextCompressor.DEFAULT_WINDOW_SIZE);

        StringBuilder obsBuilder = new StringBuilder();
        if (!win.rollingSummary().isBlank()) {
            obsBuilder.append(win.rollingSummary()).append("\n");
        }
        for (ToolExecutionResult o : win.recentObservations()) {
            String compactData = contextCompressor.compressToolOutput(o.toolName(), String.valueOf(o.data()), 900).compressedText();
            obsBuilder.append("- tool=").append(o.toolName())
                    .append(" success=").append(o.success())
                    .append(" summary=").append(o.summary())
                    .append(" data=").append(compactData)
                    .append("\n");
        }
        String observations = obsBuilder.length() == 0 ? "(暂无，尚未调用任何工具)" : obsBuilder.toString().trim();

        String noThinkPrefix = disableThinking ? "/no_think\n" : "";
        return """
                %s你是生产级微服务故障排查专家 OpsPilot。
                你必须严格只输出一个合法 JSON 对象，不要包含 Markdown 代码块、不要输出额外解释文字。

                当前告警 / 任务：
                %s
                service: %s

                相关历史故障记忆：
                %s

                可用工具（只能从这里选择 toolName）：
                %s

                已执行的工具观察结果：
                %s

                决策规则：
                1. 如果还没有足够的真实证据，请先调用 1 个最相关的只读诊断工具（如 query_slow_sql / query_db_connection_pool / query_redis_memory_stats / query_redis_hotkeys / query_metrics / list_k8s_pods / query_error_logs / list_deployments）。
                2. 如果已经通过 query_slow_sql 发现真实的异常慢查询（如包含 pg_sleep 或长耗时活跃 SQL）且获得了它的整数 pid，并且尚未调用 kill_slow_query，请提议调用 kill_slow_query（高危写操作会自动触发人工审批门禁！），参数必须包含 service 和整数 queryThreadId（填真实 pid）。
                3. 不要重复调用已经调用过且成功的同一个工具。
                4. 当证据充分或写操作已经完成/被拒绝时，设置 finalAnswer=true，给出简洁清晰的中文 Markdown 诊断报告（包含发现的真实指标/SQL/PID/容器信息与处置结果）。

                输出 JSON 格式（二选一）：
                {"thought":"一句话说明下一步推理","finalAnswer":false,"toolName":"工具名","toolArgs":{"参数名":"参数值"}}
                或
                {"thought":"一句话总结","finalAnswer":true,"content":"Markdown格式诊断报告"}
                """.formatted(
                noThinkPrefix,
                state.getAlertMessage(),
                state.getServiceName() == null ? "local-infra" : state.getServiceName(),
                memoryBlock,
                toolCatalog,
                observations
        );
    }

    public static LlmResponse parseResponse(ObjectMapper mapper, String raw, int promptTokens, int completionTokens) {
        if (raw == null || raw.isBlank()) {
            return LlmResponse.answer("模型返回空内容。", "(空响应)", promptTokens, completionTokens);
        }

        // 1. Strip <think>...</think> blocks (and lone trailing </think> emitted by some Ollama builds)
        String fallbackThought = "基于当前真实观测数据进行推理...";
        String withoutThink = raw;
        int thinkStart = withoutThink.indexOf("<think>");
        while (thinkStart >= 0) {
            int thinkEnd = withoutThink.indexOf("</think>", thinkStart);
            if (thinkEnd < 0) {
                withoutThink = withoutThink.substring(0, thinkStart);
                break;
            }
            String extracted = withoutThink.substring(thinkStart + 7, thinkEnd).trim();
            if (!extracted.isEmpty()) {
                fallbackThought = extracted.length() > 160 ? extracted.substring(0, 157) + "..." : extracted;
            }
            withoutThink = withoutThink.substring(0, thinkStart) + withoutThink.substring(thinkEnd + 8);
            thinkStart = withoutThink.indexOf("<think>");
        }
        int loneClose = withoutThink.lastIndexOf("</think>");
        if (loneClose >= 0) {
            String extracted = withoutThink.substring(0, loneClose).trim();
            if (!extracted.isEmpty()) {
                fallbackThought = extracted.length() > 160 ? extracted.substring(0, 157) + "..." : extracted;
            }
            withoutThink = withoutThink.substring(loneClose + 8).trim();
        }

        // 2. Strip markdown code fences and locate first balanced JSON object
        String stripped = stripCodeFences(withoutThink);
        String jsonCandidate = extractFirstJsonObject(stripped);
        if (jsonCandidate == null) {
            log.warn("No balanced JSON object found in LLM output, returning as final answer. raw={}", raw);
            return LlmResponse.answer(fallbackThought, stripped.isBlank() ? raw.trim() : stripped, promptTokens, completionTokens);
        }

        try {
            JsonNode node = mapper.readTree(jsonCandidate);
            String thought = node.path("thought").asText(fallbackThought);
            boolean finalAnswer = node.path("finalAnswer").asBoolean(false);
            if (finalAnswer) {
                return LlmResponse.answer(thought, node.path("content").asText(stripped), promptTokens, completionTokens);
            }
            String toolName = node.path("toolName").asText("").trim();
            if (toolName.isEmpty()) {
                return LlmResponse.answer(thought, node.path("content").asText(stripped), promptTokens, completionTokens);
            }
            Map<String, Object> args = new LinkedHashMap<>();
            JsonNode argsNode = node.path("toolArgs");
            if (argsNode.isObject()) {
                argsNode.fields().forEachRemaining(e -> args.put(e.getKey(), jsonValue(e.getValue())));
            }
            return LlmResponse.toolCall(thought, toolName, args, promptTokens, completionTokens);
        } catch (Exception ex) {
            log.warn("Failed to parse LLM JSON output, falling back to final answer. candidate={}", jsonCandidate, ex);
            return LlmResponse.answer(fallbackThought, stripped, promptTokens, completionTokens);
        }
    }

    private static String stripCodeFences(String text) {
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

    private static String extractFirstJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (!inString) {
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return text.substring(start, i + 1);
                    }
                }
            }
        }
        return null;
    }

    private static Object jsonValue(JsonNode value) {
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
        return "openai(" + modelName + ")";
    }
}
