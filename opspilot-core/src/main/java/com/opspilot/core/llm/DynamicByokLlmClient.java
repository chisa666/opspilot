package com.opspilot.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.GraphState;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.core.context.ContextCompressor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Stateless per-request BYOK (Bring Your Own Key) OpenAI-compatible HTTP client.
 * Supports single endpoint calls, multi-site ordered failover aggregation, and /v1/models discovery.
 * Never logs or persists user API keys, and blocks private/metadata hosts in public demo mode (SSRF guard).
 */
@Component
public class DynamicByokLlmClient {

    private static final Logger log = LoggerFactory.getLogger(DynamicByokLlmClient.class);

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

    public record FailoverCallResult(
            LlmResponse response,
            String usedProvider,
            String usedModel,
            int attemptedCount,
            List<String> failedProviders
    ) {
    }

    public FailoverCallResult planNextWithFailover(
            GraphState state,
            List<ToolDescriptor> availableTools,
            LlmRoutingConfig config
    ) {
        List<LlmOverride> endpoints = config == null ? List.of() : config.validEndpoints();
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("未提供有效的模型接口配置");
        }

        List<String> failedProviders = new ArrayList<>();
        int attempted = 0;
        for (LlmOverride endpoint : endpoints) {
            attempted++;
            String label = endpoint.displayName() + "/" + endpoint.model().trim();
            try {
                LlmResponse response = planNext(state, availableTools, endpoint);
                return new FailoverCallResult(
                        response,
                        endpoint.displayName(),
                        endpoint.model().trim(),
                        attempted,
                        List.copyOf(failedProviders)
                );
            } catch (RuntimeException ex) {
                String safeError = sanitizeSecret(ex.getMessage(), endpoint.apiKey());
                failedProviders.add(label + " (" + truncate(safeError, 120) + ")");
                log.warn("BYOK endpoint failed [{}/{}] {}: {}", attempted, endpoints.size(), label, safeError);
            }
        }
        throw new IllegalStateException("所有模型节点均调用失败 (" + attempted + " 个)：" + String.join("；", failedProviders));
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
                String safeBody = sanitizeSecret(truncate(resp.body(), 200), override.apiKey());
                throw new IllegalStateException("BYOK 模型调用失败 (HTTP " + resp.statusCode() + "): " + safeBody);
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
            int completionTokens = root.path("usage").path("completion_tokens").asInt(0);
            return SpringAiLlmClient.parseResponse(objectMapper, content, promptTokens, completionTokens);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            String safeMsg = sanitizeSecret(ex.getMessage(), override.apiKey());
            throw new IllegalStateException("BYOK 模型连接异常: " + safeMsg, ex);
        }
    }

    public Map<String, Object> fetchModels(String baseUrl, String apiKey) {
        long t0 = System.currentTimeMillis();
        try {
            if (baseUrl == null || baseUrl.isBlank()) {
                return Map.of("ok", false, "models", List.of(), "count", 0, "latencyMs", 0,
                        "message", "请先填写站点 Base URL");
            }
            String modelsUrl = normalizeModelsUrl(baseUrl);
            validateUrl(modelsUrl, publicDemo);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(modelsUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("Accept", "application/json")
                    .GET();
            if (apiKey != null && !apiKey.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey.trim());
            }

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latency = System.currentTimeMillis() - t0;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String safeBody = sanitizeSecret(truncate(resp.body(), 180), apiKey);
                return Map.of("ok", false, "models", List.of(), "count", 0, "latencyMs", latency,
                        "message", "HTTP " + resp.statusCode() + ": " + safeBody);
            }

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode data = root.path("data");
            Set<String> modelSet = new TreeSet<>();
            if (data.isArray()) {
                for (JsonNode item : data) {
                    String id = item.path("id").asText("").trim();
                    if (!id.isEmpty()) {
                        modelSet.add(id);
                    }
                }
            }
            List<String> models = List.copyOf(new LinkedHashSet<>(modelSet));
            return Map.of(
                    "ok", true,
                    "models", models,
                    "count", models.size(),
                    "latencyMs", latency,
                    "message", "已拉取 " + models.size() + " 个可用模型（" + latency + "ms）"
            );
        } catch (Exception ex) {
            String safeMsg = sanitizeSecret(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), apiKey);
            return Map.of("ok", false, "models", List.of(), "count", 0,
                    "latencyMs", System.currentTimeMillis() - t0, "message", safeMsg);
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
                        "provider", override.displayName(),
                        "message", "连接成功：" + override.displayName() + " / " + override.model().trim() + "（" + latency + "ms）");
            }
            String safeBody = sanitizeSecret(truncate(resp.body(), 180), override.apiKey());
            return Map.of("ok", false, "latencyMs", latency, "model", override.model().trim(),
                    "provider", override.displayName(),
                    "message", "HTTP " + resp.statusCode() + ": " + safeBody);
        } catch (Exception ex) {
            String safeMsg = sanitizeSecret(
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(),
                    override == null ? null : override.apiKey()
            );
            return Map.of("ok", false, "latencyMs", System.currentTimeMillis() - t0, "message", safeMsg);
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

    public static String normalizeModelsUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/chat/completions")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/chat/completions".length());
        }
        if (trimmed.endsWith("/models")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/models";
        }
        return trimmed + "/v1/models";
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

    private static String sanitizeSecret(String text, String secret) {
        if (text == null) {
            return "";
        }
        if (secret != null && !secret.isBlank()) {
            return text.replace(secret.trim(), "***");
        }
        return text;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
