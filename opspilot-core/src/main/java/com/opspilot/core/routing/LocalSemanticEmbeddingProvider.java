package com.opspilot.core.routing;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Zero-API deterministic semantic embedding provider using feature-hashing over
 * English word tokens, CJK bigrams, and ops domain synonym expansion (1536-dim L2-normalized vector,
 * matching PostgreSQL pgvector HNSW column dimension directly).
 */
@Component
public class LocalSemanticEmbeddingProvider implements TextEmbeddingProvider {

    public static final int DIMENSIONS = 1536;

    private static final Map<String, List<String>> DOMAIN_SYNONYMS = Map.ofEntries(
            Map.entry("延迟", List.of("latency", "p99", "slow", "metrics")),
            Map.entry("p99", List.of("latency", "metrics", "trace", "slow")),
            Map.entry("慢sql", List.of("sql", "slow", "mysql", "database", "index", "query_slow_sql")),
            Map.entry("sql", List.of("slow", "mysql", "database", "index", "explain")),
            Map.entry("连接池", List.of("hikari", "druid", "db", "pool", "connection", "mysql")),
            Map.entry("hikaricp", List.of("hikari", "pool", "connection", "sql", "database", "metrics")),
            Map.entry("500", List.of("error", "logs", "exception", "metrics", "rollback")),
            Map.entry("429", List.of("rate", "limit", "sentinel", "gateway", "throttle", "update_rate_limit")),
            Map.entry("限流", List.of("rate", "limit", "sentinel", "429", "gateway", "update_rate_limit")),
            Map.entry("热键", List.of("redis", "hotkey", "cache", "breakdown", "update_rate_limit")),
            Map.entry("缓存", List.of("redis", "cache", "hit", "hotkey", "evict")),
            Map.entry("redis", List.of("cache", "hotkey", "slowlog", "memory")),
            Map.entry("oom", List.of("jvm", "gc", "heap", "memory", "leak", "pod", "restart", "rollback")),
            Map.entry("gc", List.of("jvm", "heap", "fullgc", "oom", "memory")),
            Map.entry("超时", List.of("timeout", "downstream", "thread", "circuit", "retry", "rollback")),
            Map.entry("级联", List.of("downstream", "dependency", "circuit", "thread", "timeout")),
            Map.entry("发布", List.of("deploy", "release", "version", "rollback", "change")),
            Map.entry("回滚", List.of("rollback", "release", "version", "deploy"))
    );

    @Override
    public float[] embed(String text) {
        float[] vec = new float[DIMENSIONS];
        if (text == null || text.isBlank()) {
            return vec;
        }
        List<String> tokens = tokenizeWithSynonyms(text);
        for (String token : tokens) {
            int hash = token.hashCode();
            int idx = Math.floorMod(hash, DIMENSIONS);
            float sign = (hash & 1) == 0 ? 1.0f : -1.0f;
            vec[idx] += sign;
        }
        normalize(vec);
        return vec;
    }

    public static List<String> tokenizeWithSynonyms(String text) {
        List<String> base = tokenize(text);
        List<String> expanded = new ArrayList<>(base);
        String lower = text.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> entry : DOMAIN_SYNONYMS.entrySet()) {
            if (lower.contains(entry.getKey())) {
                expanded.addAll(entry.getValue());
            }
        }
        return expanded;
    }

    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder word = new StringBuilder();
        StringBuilder cjk = new StringBuilder();

        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-') {
                flushCjk(cjk, tokens);
                word.append(ch);
            } else if (isCjk(ch)) {
                flushWord(word, tokens);
                cjk.append(ch);
            } else {
                flushWord(word, tokens);
                flushCjk(cjk, tokens);
            }
        }
        flushWord(word, tokens);
        flushCjk(cjk, tokens);
        return tokens;
    }

    private static void flushWord(StringBuilder sb, List<String> tokens) {
        if (sb.length() > 0) {
            String w = sb.toString();
            tokens.add(w);
            if (w.contains("_") || w.contains("-")) {
                for (String part : w.split("[_-]+")) {
                    if (!part.isBlank()) {
                        tokens.add(part);
                    }
                }
            }
            sb.setLength(0);
        }
    }

    private static void flushCjk(StringBuilder sb, List<String> tokens) {
        if (sb.length() == 0) {
            return;
        }
        String s = sb.toString();
        if (s.length() == 1) {
            tokens.add(s);
        } else {
            for (int i = 0; i < s.length() - 1; i++) {
                tokens.add(s.substring(i, i + 2));
            }
        }
        sb.setLength(0);
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS;
    }

    private static void normalize(float[] vec) {
        double sumSq = 0.0;
        for (float v : vec) {
            sumSq += v * v;
        }
        if (sumSq <= 1e-12) {
            return;
        }
        float norm = (float) Math.sqrt(sumSq);
        for (int i = 0; i < vec.length; i++) {
            vec[i] /= norm;
        }
    }

    public static double cosine(float[] a, float[] b) {
        double dot = 0.0;
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            dot += a[i] * b[i];
        }
        return dot;
    }

    @Override
    public String providerName() {
        return "local-hash-semantic-1536d";
    }
}
