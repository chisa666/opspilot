package com.opspilot.core.context;

import com.opspilot.common.model.ToolExecutionResult;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Context Engineering utility preventing context overflow and stabilizing LLM KV-Cache prefixes:
 * - Compresses verbose tool outputs/logs by keeping high-signal lines (ERROR/WARN/Exception/SQL/metrics)
 *   and collapsing repetitive noise.
 * - Maintains a sliding window over recent observations plus a compact rolling summary for older steps.
 */
@Component
public class ContextCompressor {

    public static final int DEFAULT_MAX_CHARS = 1200;
    public static final int DEFAULT_WINDOW_SIZE = 6;

    private static final List<String> HIGH_SIGNAL_KEYWORDS = List.of(
            "error", "exception", "warn", "timeout", "oom", "outofmemory", "full gc",
            "slow", "select ", "hikari", "deadlock", "429", "500", "502", "504",
            "rollback", "limit", "hotkey", "miss burst", "failed", "refused", "exhausted"
    );

    public CompressionResult compressToolOutput(String toolName, String rawText, int maxChars) {
        if (rawText == null || rawText.isEmpty()) {
            return new CompressionResult("", 0, 0, 0.0);
        }
        int originalLen = rawText.length();
        int cap = Math.max(120, maxChars);
        if (originalLen <= cap) {
            return new CompressionResult(rawText, originalLen, originalLen, 0.0);
        }

        String[] lines = rawText.split("\\R");
        Map<String, Integer> dedupCount = new LinkedHashMap<>();
        List<String> highSignal = new ArrayList<>();
        List<String> other = new ArrayList<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // Strip leading ISO timestamp to deduplicate repetitive log noise accurately
            String sigKey = trimmed.replaceFirst("^\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z?\\s*", "");
            int count = dedupCount.merge(sigKey, 1, Integer::sum);
            if (count > 1) {
                continue;
            }
            if (isHighSignal(trimmed)) {
                highSignal.add(trimmed);
            } else {
                other.add(trimmed);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[compressed:").append(toolName).append(" orig=").append(originalLen).append("c] ");

        for (String line : highSignal) {
            if (sb.length() + line.length() + 1 > cap) {
                break;
            }
            sb.append(line).append('\n');
        }
        if (sb.length() < cap / 2) {
            for (String line : other) {
                if (sb.length() + line.length() + 1 > cap) {
                    break;
                }
                sb.append(line).append('\n');
            }
        }

        int collapsed = Math.max(0, lines.length - dedupCount.size());
        if (collapsed > 0 && sb.length() + 40 <= cap) {
            sb.append("[...collapsed ").append(collapsed).append(" repetitive lines]");
        }

        String compressed = sb.length() > cap ? sb.substring(0, cap - 3) + "..." : sb.toString().trim();
        double savedPct = Math.round((1.0 - ((double) compressed.length() / originalLen)) * 1000.0) / 10.0;
        return new CompressionResult(compressed, originalLen, compressed.length(), Math.max(0.0, savedPct));
    }

    public WindowedContext buildWorkingContext(List<ToolExecutionResult> observations, int windowSize) {
        if (observations == null || observations.isEmpty()) {
            return new WindowedContext("", List.of(), 0, 0);
        }
        int safeWindow = Math.max(1, windowSize);
        if (observations.size() <= safeWindow) {
            return new WindowedContext("", List.copyOf(observations), 0, observations.size());
        }
        int split = observations.size() - safeWindow;
        List<ToolExecutionResult> older = observations.subList(0, split);
        List<ToolExecutionResult> recent = List.copyOf(observations.subList(split, observations.size()));

        StringBuilder summary = new StringBuilder();
        summary.append("[Rolling Summary of ").append(older.size()).append(" earlier tool calls]\n");
        for (ToolExecutionResult obs : older) {
            summary.append("- ").append(obs.toolName())
                    .append(obs.success() ? " [OK]: " : " [FAIL]: ")
                    .append(truncate(obs.summary(), 120))
                    .append('\n');
        }
        return new WindowedContext(summary.toString().trim(), recent, older.size(), recent.size());
    }

    private boolean isHighSignal(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        for (String kw : HIGH_SIGNAL_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    public record CompressionResult(
            String compressedText,
            int originalChars,
            int compressedChars,
            double savedPct
    ) {
    }

    public record WindowedContext(
            String rollingSummary,
            List<ToolExecutionResult> recentObservations,
            int summarizedCount,
            int keptVerbatimCount
    ) {
    }
}
