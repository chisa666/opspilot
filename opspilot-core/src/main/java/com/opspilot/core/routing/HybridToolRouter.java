package com.opspilot.core.routing;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hybrid Tool RAG router combining BM25 lexical scoring + dense vector similarity
 * via Reciprocal Rank Fusion (RRF) to keep LLM tool-schema prompts compact and accurate.
 */
@Service
public class HybridToolRouter {

    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;
    private static final double RRF_K = 60.0;
    private static final int DEFAULT_TOP_K = 8;

    private final TextEmbeddingProvider embeddingProvider;
    private final List<IndexedTool> index = new ArrayList<>();
    private final Map<String, Integer> docFreq = new HashMap<>();
    private final double avgDocLength;
    private final int fullCatalogEstimatedTokens;

    public HybridToolRouter(OpsToolRegistry toolRegistry, TextEmbeddingProvider embeddingProvider) {
        this.embeddingProvider = embeddingProvider;
        int totalLen = 0;
        int totalChars = 0;

        for (ToolDescriptor desc : toolRegistry.listDescriptors()) {
            String docText = desc.name() + " " + desc.category() + " " + desc.description()
                    + " " + String.join(" ", desc.tags()) + " " + String.join(" ", desc.parameters().keySet());
            List<String> tokens = LocalSemanticEmbeddingProvider.tokenizeWithSynonyms(docText);
            Map<String, Integer> tf = new HashMap<>();
            for (String tok : tokens) {
                tf.merge(tok, 1, Integer::sum);
            }
            for (String uniqueTok : tf.keySet()) {
                docFreq.merge(uniqueTok, 1, Integer::sum);
            }
            float[] vector = embeddingProvider.embed(docText);
            int schemaTokens = estimateTokens(desc);
            totalLen += tokens.size();
            totalChars += schemaTokens;
            index.add(new IndexedTool(desc, tf, tokens.size(), vector, schemaTokens));
        }

        this.avgDocLength = index.isEmpty() ? 1.0 : (double) totalLen / index.size();
        this.fullCatalogEstimatedTokens = totalChars;
    }

    public ToolRouteResult route(String query) {
        return route(query, DEFAULT_TOP_K);
    }

    public ToolRouteResult route(String query, int requestedTopK) {
        int topK = Math.max(1, Math.min(requestedTopK, index.size()));
        List<String> queryTokens = LocalSemanticEmbeddingProvider.tokenizeWithSynonyms(query == null ? "" : query);
        float[] queryVec = embeddingProvider.embed(query == null ? "" : query);

        int n = index.size();
        double[] bm25Scores = new double[n];
        double[] vecScores = new double[n];

        for (int i = 0; i < n; i++) {
            IndexedTool tool = index.get(i);
            bm25Scores[i] = computeBm25(queryTokens, tool);
            vecScores[i] = Math.max(0.0, LocalSemanticEmbeddingProvider.cosine(queryVec, tool.vector()));
        }

        List<Integer> bm25Order = sortIndicesByScoreDesc(bm25Scores);
        List<Integer> vecOrder = sortIndicesByScoreDesc(vecScores);

        double[] bm25Rank = new double[n];
        double[] vecRank = new double[n];
        for (int r = 0; r < n; r++) {
            bm25Rank[bm25Order.get(r)] = r + 1;
            vecRank[vecOrder.get(r)] = r + 1;
        }

        List<ToolRouteResult.ScoredTool> scored = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            IndexedTool tool = index.get(i);
            double rrf = (1.0 / (RRF_K + bm25Rank[i])) + (1.0 / (RRF_K + vecRank[i]));
            // Slight boost when lexical hit is actually positive
            if (bm25Scores[i] > 0) {
                rrf += 0.002;
            }
            scored.add(new ToolRouteResult.ScoredTool(
                    tool.descriptor().name(),
                    tool.descriptor().category(),
                    tool.descriptor().riskLevel().name(),
                    round4(bm25Scores[i]),
                    round4(vecScores[i]),
                    round4(rrf)
            ));
        }

        scored.sort(Comparator.comparingDouble(ToolRouteResult.ScoredTool::rrfScore).reversed());

        Map<String, IndexedTool> byName = new LinkedHashMap<>();
        for (IndexedTool t : index) {
            byName.put(t.descriptor().name(), t);
        }

        Set<String> chosenNames = new LinkedHashSet<>();
        for (ToolRouteResult.ScoredTool s : scored) {
            if (chosenNames.size() >= topK) {
                break;
            }
            chosenNames.add(s.toolName());
        }

        // Ensure core diagnostic triad + matching remediation tool coverage when topK >= 6
        if (topK >= 6) {
            ensureCoreCoverage(query == null ? "" : query, chosenNames, topK);
        }

        List<ToolDescriptor> selected = new ArrayList<>();
        int routedTokens = 0;
        for (String name : chosenNames) {
            IndexedTool t = byName.get(name);
            if (t != null) {
                selected.add(t.descriptor());
                routedTokens += t.estimatedTokens();
            }
        }

        double savedPct = fullCatalogEstimatedTokens == 0
                ? 0.0
                : Math.max(0.0, (1.0 - ((double) routedTokens / fullCatalogEstimatedTokens)) * 100.0);

        return new ToolRouteResult(
                query,
                selected,
                scored.subList(0, Math.min(topK, scored.size())),
                index.size(),
                selected.size(),
                fullCatalogEstimatedTokens,
                routedTokens,
                Math.round(savedPct * 10.0) / 10.0
        );
    }

    private void ensureCoreCoverage(String query, Set<String> chosenNames, int topK) {
        String lower = query.toLowerCase();
        List<String> mustConsider = new ArrayList<>();
        mustConsider.add("query_metrics");
        mustConsider.add("query_error_logs");
        mustConsider.add("list_deployments");

        if (lower.contains("sql") || lower.contains("pool") || lower.contains("hikari")
                || lower.contains("pg_sleep") || lower.contains("postgres") || lower.contains("pid")
                || lower.contains("连接池") || lower.contains("数据库") || lower.contains("慢查询")) {
            mustConsider.add("query_slow_sql");
            mustConsider.add("query_db_connection_pool");
            if (lower.contains("pg_sleep") || lower.contains("postgres") || lower.contains("pid") || lower.contains("慢查询")) {
                mustConsider.add("kill_slow_query");
            } else {
                mustConsider.add("rollback_release");
            }
        } else if (lower.contains("429") || lower.contains("限流") || lower.contains("redis")
                || lower.contains("热键") || lower.contains("hotkey") || lower.contains("大键")) {
            mustConsider.add("query_redis_hotkeys");
            mustConsider.add("query_redis_memory_stats");
            if (lower.contains("大键") || lower.contains("evict") || lower.contains("删除")) {
                mustConsider.add("evict_cache_key");
            } else {
                mustConsider.add("update_rate_limit");
            }
        } else if (lower.contains("docker") || lower.contains("容器") || lower.contains("git") || lower.contains("jvm")) {
            mustConsider.add("list_k8s_pods");
            mustConsider.add("query_jvm_gc_stats");
        } else if (lower.contains("oom") || lower.contains("gc") || lower.contains("超时")
                || lower.contains("rollback") || lower.contains("回滚")) {
            mustConsider.add("rollback_release");
        }

        // Replace lowest-ranked non-essential entries if a core tool wasn't already picked
        List<String> list = new ArrayList<>(chosenNames);
        for (String candidate : mustConsider) {
            if (chosenNames.contains(candidate)) {
                continue;
            }
            if (list.size() >= topK) {
                for (int i = list.size() - 1; i >= 0; i--) {
                    String current = list.get(i);
                    if (!mustConsider.contains(current)) {
                        list.remove(i);
                        break;
                    }
                }
            }
            if (list.size() < topK) {
                list.add(candidate);
            }
            chosenNames.clear();
            chosenNames.addAll(list);
        }
    }

    private double computeBm25(List<String> queryTokens, IndexedTool doc) {
        int n = index.size();
        double score = 0.0;
        for (String qt : queryTokens) {
            int tf = doc.termFreq().getOrDefault(qt, 0);
            if (tf == 0) {
                continue;
            }
            int df = docFreq.getOrDefault(qt, 0);
            double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
            double denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * doc.docLength() / avgDocLength);
            score += idf * (tf * (BM25_K1 + 1.0)) / denom;
        }
        return score;
    }

    private List<Integer> sortIndicesByScoreDesc(double[] scores) {
        List<Integer> order = new ArrayList<>(scores.length);
        for (int i = 0; i < scores.length; i++) {
            order.add(i);
        }
        order.sort((a, b) -> Double.compare(scores[b], scores[a]));
        return order;
    }

    private int estimateTokens(ToolDescriptor d) {
        String schemaLike = "{\"name\":\"" + d.name() + "\",\"description\":\"" + d.description()
                + "\",\"risk\":\"" + d.riskLevel().name() + "\",\"parameters\":" + d.parameters() + "}";
        // Approximate JSON + mixed CJK/English token count
        return Math.max(40, (int) Math.ceil(schemaLike.length() / 2.2));
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    public boolean isHighRisk(String toolName) {
        return index.stream()
                .filter(t -> t.descriptor().name().equals(toolName))
                .anyMatch(t -> t.descriptor().riskLevel() == ToolRiskLevel.HIGH_RISK_WRITE);
    }

    private record IndexedTool(
            ToolDescriptor descriptor,
            Map<String, Integer> termFreq,
            int docLength,
            float[] vector,
            int estimatedTokens
    ) {
    }
}
