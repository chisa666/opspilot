package com.opspilot.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.core.context.ContextCompressor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stateless per-request BYOK (Bring Your Own Key) OpenAI-compatible HTTP client.
 * Never logs or persists user API keys, and blocks private/metadata hosts in public demo mode (SSRF guard).
 */
@Component
public class DynamicByokLlmClient {

    private final ObjectMapper objectMapper;
    private final ContextCompressor contextCompressor;
    private final boolean disableThinking;
    private final boolean publicDemo;
    private final HttpClient httpClient;

    public DynamicByokLlmClient(
            ObjectMapper objectMapper,
            ContextCompressor contextCompressor,
            @Value("${opspilot.llm.disable-thinking:true}") boolean disableThinking,
            @Value("${opspilot.public-demo:false}") boolean publicDemo
    ) {
        this.objectMapper = objectMapper;
        this.contextCompressor = contextCompressor;
        this.disableThinking = disableThinking;
        this.publicDemo = publicDemo;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public LlmResponse planNext(GraphState state, List<ToolDescriptor> availableTools, LlmOverride override) {
        String endpoint = normalizeChatCompletionsUrl(override.baseUrl());
        validateUrl(endpoint, publicDemo);

        String promptText = SpringAiLlmClient.buildPromptText(state, availableTools, contextCompressor, disableThinking);
        Map<String, Object> body = Map.of(
                "model", override.model().trim(),
                "temperature", 0.1,
                "messages", List.of(Map.of("role", "user", "content", promptText))
        );

        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (override.apiKey() != null && !override.apiKey().isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + override.apiKey().trim());
            }

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("BYOK 模型调用失败 (HTTP " + resp.statusCode() + "): " + truncate(resp.body(), 200));
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
            int completionTokens = root.path("usage").path("completion_tokens").asInt(0);
            return SpringAiLlmClient.parseResponse(objectMapper, content, promptTokens, completionTokens);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("BYOK 模型连接异常: " + ex.getMessage(), ex);
        }
    }

    public Map<String, Object> testConnection(LlmOverride override) {
        long t0 = System.currentTimeMillis();
        try {
            if (override == null || !override.isValid()) {
                return Map.of("ok", false, "message", "请填写完整的 Base URL 和 Model 名称", "latencyMs", 0);
            }
            String endpoint = normalizeChatCompletionsUrl(override.baseUrl());
            validateUrl(endpoint, publicDemo);

            Map<String, Object> body = Map.of(
                    "model", override.model().trim(),
                    "max_tokens", 8,
                    "temperature", 0.0,
                    "messages", List.of(Map.of("role", "user", "content", "Reply with OK"))
            );
            String json = objectMapper.writeValueAsString(body);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (override.apiKey() != null && !override.apiKey().isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + override.apiKey().trim());
            }
            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latency = System.currentTimeMillis() - t0;
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return Map.of("ok", true, "latencyMs", latency, "model", override.model().trim(),
                        "message", "连接成功（" + latency + "ms）");
            }
            return Map.of("ok", false, "latencyMs", latency, "model", override.model().trim(),
                    "message", "HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 180));
        } catch (Exception ex) {
            return Map.of("ok", false, "latencyMs", System.currentTimeMillis() - t0,
                    "message", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
    }

    public static String normalizeChatCompletionsUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/chat/completions";
        }
        return trimmed + "/v1/chat/completions";
    }

    public static void validateUrl(String url, boolean publicDemoMode) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception ex) {
            throw new IllegalArgumentException("无效的 Base URL: " + url);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("仅支持 http:// 或 https:// 协议");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank()) {
            throw new IllegalArgumentException("Base URL 缺少主机名");
        }
        if (publicDemoMode && isPrivateOrLocalHost(host)) {
            throw new IllegalArgumentException("公网演示模式已启用 SSRF 防护，禁止访问本地或内网地址: " + host);
        }
    }

    private static boolean isPrivateOrLocalHost(String host) {
        if ("localhost".equals(host) || "0.0.0.0".equals(host) || "::1".equals(host) || "[::1]".equals(host)) {
            return true;
        }
        if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("169.254.") || host.startsWith("192.168.")) {
            return true;
        }
        if (host.startsWith("172.")) {
            String[] parts = host.split("\\.");
            if (parts.length >= 2) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    if (second >= 16 && second <= 31) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
