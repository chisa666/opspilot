package com.opspilot.core.routing;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.mcp.tool.OpsToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * Hybrid Tool RAG router supporting pluggable retrieval strategies for ablation benchmarking:
 * BM25_ONLY, VECTOR_ONLY, HYBRID_LINEAR, HYBRID_RRF, and HYBRID_RRF_WITH_RULES.
 * Guarantees that returned rankings always match selectedTools 1-to-1.
 */
@Service
public class HybridToolRouter {

    private static final Logger log = LoggerFactory.getLogger(HybridToolRouter.class);
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;
    private static final double RRF_K = 60.0;
    private static final int DEFAULT_TOP_K = 8;
    private static final List<String> FIXED_TOP_8_TOOLS = List.of(
            "query_metrics",
            "query_error_logs",
            "list_deployments",
            "query_slow_sql",
            "rollback_release",
            "update_rate_limit",
            "query_redis_hotkeys",
            "query_thread_pool_stats"
    );

    public enum RetrievalStrategy {
        FIXED_TOP_8,
        RULES_ONLY,
        BM25_ONLY,
        VECTOR_ONLY,
        HYBRID_LINEAR,
        HYBRID_RRF,
        HYBRID_RRF_WITH_RULES
    }

    private final TextEmbeddingProvider embeddingProvider;
    private final List<IndexedTool> index = new ArrayList<>();
    private final Map<String, Integer> docFreq = new HashMap<>();
    private final double avgDocLength;
    private final int fullCatalogEstimatedTokens;
    private volatile String indexedVectorSpace;

    public HybridToolRouter(OpsToolRegistry toolRegistry, TextEmbeddingProvider embeddingProvider) {
        this.embeddingProvider = embeddingProvider;
        List<ToolDescriptor> descriptors = new ArrayList<>(toolRegistry.listDescriptors());
        List<String> docTexts = new ArrayList<>(descriptors.size());
        for (ToolDescriptor desc : descriptors) {
            docTexts.add(desc.name() + " " + desc.category() + " " + desc.description()
                    + " " + String.join(" ", desc.tags()) + " " + String.join(" ", desc.parameters().keySet()));
        }

        // Single batch call speeds up remote/local neural embedding indexing dramatically
        List<float[]> vectors = embeddingProvider.embedBatch(docTexts);

        int totalLen = 0;
        int totalChars = 0;
        for (int i = 0; i < descriptors.size(); i++) {
            ToolDescriptor desc = descriptors.get(i);
            String docText = docTexts.get(i);
            List<String> tokens = LocalSemanticEmbeddingProvider.tokenizeWithSynonyms(docText);
            Map<String, Integer> tf = new HashMap<>();
            for (String tok : tokens) {
                tf.merge(tok, 1, Integer::sum);
            }
            for (String uniqueTok : tf.keySet()) {
                docFreq.merge(uniqueTok, 1, Integer::sum);
            }
            int schemaTokens = estimateTokens(desc);
            totalLen += tokens.size();
            totalChars += schemaTokens;
            index.add(new IndexedTool(desc, docText, tf, tokens.size(), vectors.get(i), schemaTokens));
        }

        this.avgDocLength = index.isEmpty() ? 1.0 : (double) totalLen / index.size();
        this.fullCatalogEstimatedTokens = totalChars;
        this.indexedVectorSpace = embeddingProvider.providerName();
        log.info("Indexed {} tools for HybridToolRouter using embeddingProvider={}",
                index.size(), this.indexedVectorSpace);
    }

    public ToolRouteResult route(String query) {
        return route(query, DEFAULT_TOP_K, RetrievalStrategy.HYBRID_RRF_WITH_RULES);
    }

    public ToolRouteResult route(String query, int requestedTopK) {
        return route(query, requestedTopK, RetrievalStrategy.HYBRID_RRF_WITH_RULES);
    }

    public ToolRouteResult route(String query, int requestedTopK, RetrievalStrategy strategy) {
        return routeInternal(query, requestedTopK, strategy, this.embeddingProvider, null);
    }

    public ToolRouteResult routeWithCustomProvider(
            String query,
            int requestedTopK,
            RetrievalStrategy strategy,
            TextEmbeddingProvider customProvider,
            List<float[]> precomputedDocVectors
    ) {
        return routeInternal(query, requestedTopK, strategy, customProvider, precomputedDocVectors);
    }

    public List<String> indexedDocTexts() {
        List<String> list = new ArrayList<>(index.size());
        for (IndexedTool t : index) {
            list.add(t.docText());
        }
        return list;
    }

    public String embeddingProviderName() {
        return embeddingProvider.providerName();
    }

    private ToolRouteResult routeInternal(
            String query,
            int requestedTopK,
            RetrievalStrategy strategy,
            TextEmbeddingProvider activeProvider,
            List<float[]> customDocVectors
    ) {
        int topK = Math.max(1, Math.min(requestedTopK, index.size()));
        String safeQuery = query == null ? "" : query;
        List<String> queryTokens = LocalSemanticEmbeddingProvider.tokenizeWithSynonyms(safeQuery);

        int n = index.size();
        double[] bm25Scores = new double[n];
        double[] vecScores = new double[n];
        double maxBm25 = 0.0;

        float[] queryVec = null;
        if (strategy != RetrievalStrategy.BM25_ONLY
                && strategy != RetrievalStrategy.FIXED_TOP_8
                && strategy != RetrievalStrategy.RULES_ONLY) {
            queryVec = activeProvider.embed(safeQuery);
            // Prevent cross-vector-space cosine mismatch if provider recovered from fallback after startup
            if (customDocVectors == null && activeProvider == this.embeddingProvider) {
                String currentSpace = this.embeddingProvider.providerName();
                if (!currentSpace.equals(this.indexedVectorSpace)) {
                    synchronized (this) {
                        if (!currentSpace.equals(this.indexedVectorSpace)) {
                            List<float[]> refreshed = this.embeddingProvider.embedBatch(indexedDocTexts());
                            for (int i = 0; i < index.size(); i++) {
                                IndexedTool old = index.get(i);
                                index.set(i, new IndexedTool(old.descriptor(), old.docText(),
                                        old.termFreq(), old.docLength(), refreshed.get(i), old.estimatedTokens()));
                            }
                            this.indexedVectorSpace = this.embeddingProvider.providerName();
                            log.info("Re-indexed {} tool vectors into vector space={}", index.size(), this.indexedVectorSpace);
                        }
                    }
                }
            }
        }

        for (int i = 0; i < n; i++) {
            IndexedTool tool = index.get(i);
            bm25Scores[i] = computeBm25(queryTokens, tool);
            if (bm25Scores[i] > maxBm25) {
                maxBm25 = bm25Scores[i];
            }
            if (queryVec != null) {
                float[] docVec = customDocVectors != null ? customDocVectors.get(i) : tool.vector();
                vecScores[i] = Math.max(0.0, LocalSemanticEmbeddingProvider.cosine(queryVec, docVec));
            }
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
        Map<String, ToolRouteResult.ScoredTool> scoreByName = new HashMap<>(n);
        Map<String, IndexedTool> byName = new LinkedHashMap<>(n);

        for (int i = 0; i < n; i++) {
            IndexedTool tool = index.get(i);
            double combined;
            switch (strategy) {
                case BM25_ONLY -> combined = bm25Scores[i];
                case VECTOR_ONLY -> combined = vecScores[i];
                case HYBRID_LINEAR -> {
                    double normBm25 = maxBm25 <= 1e-12 ? 0.0 : bm25Scores[i] / maxBm25;
                    combined = 0.5 * normBm25 + 0.5 * vecScores[i];
                }
                case HYBRID_RRF, HYBRID_RRF_WITH_RULES -> {
                    combined = (1.0 / (RRF_K + bm25Rank[i])) + (1.0 / (RRF_K + vecRank[i]));
                    if (bm25Scores[i] > 0) {
                        combined += 0.002;
                    }
                }
                default -> combined = 0.0;
            }
            ToolRouteResult.ScoredTool st = new ToolRouteResult.ScoredTool(
                    tool.descriptor().name(),
                    tool.descriptor().category(),
                    tool.descriptor().riskLevel().name(),
                    round4(bm25Scores[i]),
                    round4(vecScores[i]),
                    round4(combined)
            );
            scored.add(st);
            scoreByName.put(st.toolName(), st);
            byName.put(tool.descriptor().name(), tool);
        }

        scored.sort(Comparator.comparingDouble(ToolRouteResult.ScoredTool::rrfScore).reversed());

        Set<String> chosenNames = new LinkedHashSet<>();
        if (strategy == RetrievalStrategy.FIXED_TOP_8) {
            for (String name : FIXED_TOP_8_TOOLS) {
                if (chosenNames.size() >= topK) {
                    break;
                }
                if (byName.containsKey(name)) {
                    chosenNames.add(name);
                }
            }
            for (IndexedTool t : index) {
                if (chosenNames.size() >= topK) {
                    break;
                }
                chosenNames.add(t.descriptor().name());
            }
        } else if (strategy == RetrievalStrategy.RULES_ONLY) {
            for (String name : collectRuleCandidates(safeQuery)) {
                if (chosenNames.size() >= topK) {
                    break;
                }
                if (byName.containsKey(name)) {
                    chosenNames.add(name);
                }
            }
            for (IndexedTool t : index) {
                if (chosenNames.size() >= topK) {
                    break;
                }
                chosenNames.add(t.descriptor().name());
            }
        } else {
            for (ToolRouteResult.ScoredTool s : scored) {
                if (chosenNames.size() >= topK) {
                    break;
                }
                chosenNames.add(s.toolName());
            }

            if (strategy == RetrievalStrategy.HYBRID_RRF_WITH_RULES && topK >= 6 && topK < index.size()) {
                ensureCoreCoverage(safeQuery, chosenNames, topK);
            }
        }

        List<ToolDescriptor> selected = new ArrayList<>(chosenNames.size());
        List<ToolRouteResult.ScoredTool> finalRankings = new ArrayList<>(chosenNames.size());
        int routedTokens = 0;
        for (String name : chosenNames) {
            IndexedTool t = byName.get(name);
            if (t != null) {
                selected.add(t.descriptor());
                routedTokens += t.estimatedTokens();
                ToolRouteResult.ScoredTool st = scoreByName.get(name);
                if (st != null) {
                    finalRankings.add(st);
                }
            }
        }

        double savedPct = fullCatalogEstimatedTokens == 0
                ? 0.0
                : Math.max(0.0, (1.0 - ((double) routedTokens / fullCatalogEstimatedTokens)) * 100.0);

        return new ToolRouteResult(
                query,
                selected,
                finalRankings,
                index.size(),
                selected.size(),
                fullCatalogEstimatedTokens,
                routedTokens,
                Math.round(savedPct * 10.0) / 10.0
        );
    }

    private List<String> collectRuleCandidates(String query) {
        String lower = query.toLowerCase();
        List<String> mustConsider = new ArrayList<>();
        mustConsider.add("query_metrics");
        mustConsider.add("query_error_logs");
        mustConsider.add("list_deployments");

        boolean hasRedis = lower.contains("redis") || lower.contains("热键")
                || lower.contains("hotkey") || lower.contains("hot key")
                || lower.contains("大键") || lower.contains("429") || lower.contains("限流")
                || lower.matches(".*\\bcache\\b.*") || lower.contains("缓存");

        if (lower.contains("slow sql") || lower.contains("慢sql") || lower.contains("慢查询")
                || lower.contains("pool") || lower.contains("hikari")
                || lower.contains("pg_sleep") || lower.contains("postgres") || lower.contains("pid")
                || lower.contains("连接池") || lower.contains("数据库")) {
            mustConsider.add("query_slow_sql");
            mustConsider.add("query_db_connection_pool");
            if (lower.contains("pg_sleep") || lower.contains("postgres") || lower.contains("pid")) {
                mustConsider.add("kill_slow_query");
            } else {
                mustConsider.add("rollback_release");
            }
        }
        if (hasRedis) {
            mustConsider.add("query_redis_hotkeys");
            mustConsider.add("query_redis_memory_stats");
            if (lower.contains("大键") || lower.contains("evict") || lower.contains("删除")) {
                mustConsider.add("evict_cache_key");
            } else {
                mustConsider.add("update_rate_limit");
            }
        }
        if (lower.contains("docker") || lower.contains("容器") || lower.contains("git") || lower.contains("jvm")) {
            mustConsider.add("list_k8s_pods");
            mustConsider.add("query_jvm_gc_stats");
        }
        if (lower.contains("oom") || lower.contains("gc") || lower.contains("memory leak") || lower.contains("leak")
                || lower.contains("内存泄漏") || lower.contains("rollback") || lower.contains("回滚")
                || (!hasRedis && (lower.contains("超时") || lower.contains("timeout")))) {
            mustConsider.add("rollback_release");
        }
        if (lower.contains("线程池") || lower.contains("thread pool") || lower.contains("rejected")
                || lower.contains("队列积压") || lower.contains("order-worker")
                || lower.contains("熔断") || lower.contains("circuit")) {
            mustConsider.add("query_thread_pool_stats");
            mustConsider.add("toggle_circuit_breaker");
        }
        return mustConsider;
    }

    private void ensureCoreCoverage(String query, Set<String> chosenNames, int topK) {
        List<String> mustConsider = collectRuleCandidates(query);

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
            String docText,
            Map<String, Integer> termFreq,
            int docLength,
            float[] vector,
            int estimatedTokens
    ) {
    }
}
