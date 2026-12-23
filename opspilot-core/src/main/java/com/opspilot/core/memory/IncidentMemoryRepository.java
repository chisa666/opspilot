package com.opspilot.core.memory;

import com.opspilot.common.model.IncidentMemory;

import java.util.List;
import java.util.Map;

/**
 * Storage contract for vector-indexed layered long-term memories (pgvector HNSW / H2 fallback).
 */
public interface IncidentMemoryRepository {

    IncidentMemory save(
            String memoryId,
            String serviceName,
            String memoryType,
            String title,
            String content,
            Map<String, Object> metadata,
            float[] embedding
    );

    List<IncidentMemory> searchSimilar(String serviceName, float[] queryEmbedding, int topK);

    List<IncidentMemory> listByService(String serviceName, boolean activeOnly);

    void markSuperseded(String oldMemoryId, String newMemoryId);

    long countAll();

    String backendMode();
}
