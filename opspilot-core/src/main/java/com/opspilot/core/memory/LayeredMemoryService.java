package com.opspilot.core.memory;

import com.opspilot.common.model.IncidentMemory;
import com.opspilot.core.routing.TextEmbeddingProvider;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Layered long-term memory service supporting semantic recall and automatic conflict resolution:
 * when a newer fact/postmortem supersedes an older active record (same title or high similarity),
 * the old record is deactivated and linked via supersededBy instead of polluting future prompts.
 */
@Service
public class LayeredMemoryService {

    private static final Logger log = LoggerFactory.getLogger(LayeredMemoryService.class);
    private static final double MIN_RECALL_SIMILARITY = 0.12;
    private static final double CONFLICT_SIMILARITY_THRESHOLD = 0.55;

    private final IncidentMemoryRepository repository;
    private final TextEmbeddingProvider embeddingProvider;

    public LayeredMemoryService(IncidentMemoryRepository repository, TextEmbeddingProvider embeddingProvider) {
        this.repository = repository;
        this.embeddingProvider = embeddingProvider;
    }

    @PostConstruct
    public void seedInitialPostmortems() {
        try {
            if (repository.countAll() > 0) {
                return;
            }
            saveRaw("order-service", "POSTMORTEM",
                    "order-service HikariCP 连接池耗尽历史复盘",
                    "order-service 历史上因新增缺少联合索引的全表扫描慢 SQL 导致 HikariCP 连接池打满（50/50）与 P99 飙升，优先核查最近发布版本与 query_slow_sql 并评估 rollback_release 回滚止血。",
                    Map.of("source", "seed", "severity", "P1"));
            saveRaw("product-service", "POSTMORTEM",
                    "product-service Redis 热键击穿历史复盘",
                    "product-service 大促热点商品缓存固定 TTL 易引发缓存击穿打满 MySQL CPU，建议优先调用 update_rate_limit 限流保护并开启本地二级缓存。",
                    Map.of("source", "seed", "severity", "P1"));
            saveRaw("payment-service", "POSTMORTEM",
                    "payment-service JVM OOM 内存泄漏历史复盘",
                    "payment-service 曾因静态无界集合缓存未配置过期淘汰导致老年代泄漏、频繁 Full GC 与 OOM，建议检查堆直方图并回滚问题版本。",
                    Map.of("source", "seed", "severity", "P1"));
            log.info("Seeded 3 initial Postmortem memories into {}", repository.backendMode());
        } catch (Exception ex) {
            log.warn("Skipped seeding initial memories: {}", ex.getMessage());
        }
    }

    public List<IncidentMemory> recall(String serviceName, String query, int topK) {
        float[] queryVec = embeddingProvider.embed((serviceName == null ? "" : serviceName + " ") + (query == null ? "" : query));
        List<IncidentMemory> candidates = repository.searchSimilar(serviceName, queryVec, topK);
        if (candidates.isEmpty() && serviceName != null && !serviceName.isBlank()) {
            candidates = repository.searchSimilar("", queryVec, topK);
        }
        return candidates.stream()
                .filter(m -> m.similarityScore() >= MIN_RECALL_SIMILARITY)
                .toList();
    }

    public MemoryUpsertResult recordWithConflictResolution(
            String serviceName,
            String memoryType,
            String title,
            String content,
            Map<String, Object> metadata
    ) {
        String safeService = (serviceName == null || serviceName.isBlank()) ? "global" : serviceName.trim();
        String safeType = (memoryType == null || memoryType.isBlank()) ? "SEMANTIC" : memoryType.trim().toUpperCase(Locale.ROOT);
        String newId = "mem-" + UUID.randomUUID().toString().substring(0, 8);
        String textToEmbed = safeService + " " + title + " " + content;
        float[] newVec = embeddingProvider.embed(textToEmbed);

        List<IncidentMemory> similarActive = repository.searchSimilar(safeService, newVec, 10);
        String normalizedTitle = normalizeTitle(title);

        List<String> superseded = new ArrayList<>();
        for (IncidentMemory existing : similarActive) {
            if (!existing.memoryType().equalsIgnoreCase(safeType)) {
                continue;
            }
            boolean sameTitle = normalizeTitle(existing.title()).equals(normalizedTitle);
            boolean highSim = existing.similarityScore() >= CONFLICT_SIMILARITY_THRESHOLD;
            if (sameTitle || highSim) {
                repository.markSuperseded(existing.memoryId(), newId);
                superseded.add(existing.memoryId());
                log.info("Memory conflict resolved: {} superseded by {} (sameTitle={}, sim={})",
                        existing.memoryId(), newId, sameTitle, existing.similarityScore());
            }
        }

        IncidentMemory saved = repository.save(newId, safeService, safeType, title, content, metadata, newVec);
        return new MemoryUpsertResult(saved, superseded, !superseded.isEmpty());
    }

    public List<IncidentMemory> listByService(String serviceName, boolean activeOnly) {
        return repository.listByService(serviceName, activeOnly);
    }

    public String backendMode() {
        return repository.backendMode();
    }

    private void saveRaw(String service, String type, String title, String content, Map<String, Object> metadata) {
        String id = "mem-" + UUID.randomUUID().toString().substring(0, 8);
        float[] vec = embeddingProvider.embed(service + " " + title + " " + content);
        repository.save(id, service, type, title, content, metadata, vec);
    }

    private String normalizeTitle(String title) {
        return title == null ? "" : title.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
