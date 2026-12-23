package com.opspilot.core.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.IncidentMemory;
import com.opspilot.core.routing.LocalSemanticEmbeddingProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Dual-mode vector memory repository:
 * - On PostgreSQL: native pgvector vector(1536) storage + HNSW cosine distance (<=>) query.
 * - On H2 (local/test): stores float[] JSON in embedding_json and computes exact cosine similarity in Java.
 */
@Repository
public class JdbcIncidentMemoryRepository implements IncidentMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcIncidentMemoryRepository.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final boolean postgres;

    public JdbcIncidentMemoryRepository(DataSource dataSource, JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.postgres = detectPostgres(dataSource);
        log.info("Initialized JdbcIncidentMemoryRepository with backendMode={}", backendMode());
    }

    private boolean detectPostgres(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            String name = conn.getMetaData().getDatabaseProductName();
            return name != null && name.toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            return false;
        }
    }

    @Override
    public IncidentMemory save(
            String memoryId,
            String serviceName,
            String memoryType,
            String title,
            String content,
            Map<String, Object> metadata,
            float[] embedding
    ) {
        Instant now = Instant.now();
        String metaJson = toJson(metadata == null ? Map.of() : metadata);
        if (postgres) {
            String vecLiteral = toPgVectorLiteral(embedding);
            jdbcTemplate.update(
                    """
                    INSERT INTO incident_memories
                        (memory_id, service_name, memory_type, title, content, metadata_json, embedding, is_active, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS vector), TRUE, ?, ?)
                    """,
                    memoryId, serviceName, memoryType, title, content, metaJson, vecLiteral,
                    Timestamp.from(now), Timestamp.from(now)
            );
        } else {
            String embJson = toJson(embedding);
            jdbcTemplate.update(
                    """
                    INSERT INTO incident_memories
                        (memory_id, service_name, memory_type, title, content, metadata_json, embedding_json, is_active, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?)
                    """,
                    memoryId, serviceName, memoryType, title, content, metaJson, embJson,
                    Timestamp.from(now), Timestamp.from(now)
            );
        }
        return new IncidentMemory(
                memoryId, serviceName, memoryType, title, content,
                metadata == null ? Map.of() : Map.copyOf(metadata),
                null, true, 1.0, now, now
        );
    }

    @Override
    public List<IncidentMemory> searchSimilar(String serviceName, float[] queryEmbedding, int topK) {
        String safeService = serviceName == null ? "" : serviceName.trim();
        int safeK = Math.max(1, Math.min(topK, 50));

        if (postgres) {
            String vecLiteral = toPgVectorLiteral(queryEmbedding);
            return jdbcTemplate.query(
                    """
                    SELECT memory_id, service_name, memory_type, title, content, metadata_json,
                           superseded_by, is_active, created_at, updated_at,
                           (1 - (embedding <=> CAST(? AS vector))) AS similarity
                    FROM incident_memories
                    WHERE is_active = TRUE
                      AND (? = '' OR service_name = ?)
                    ORDER BY embedding <=> CAST(? AS vector) ASC
                    LIMIT ?
                    """,
                    (rs, rowNum) -> mapRow(rs, rs.getDouble("similarity")),
                    vecLiteral, safeService, safeService, vecLiteral, safeK
            );
        }

        // H2 fallback: load active rows and rank by exact cosine similarity
        String sql = safeService.isEmpty()
                ? "SELECT * FROM incident_memories WHERE is_active = TRUE"
                : "SELECT * FROM incident_memories WHERE is_active = TRUE AND service_name = ?";
        List<IncidentMemory> scored = jdbcTemplate.query(
                sql,
                (rs, rowNum) -> {
                    float[] vec = fromJsonVector(rs.getString("embedding_json"));
                    double sim = LocalSemanticEmbeddingProvider.cosine(queryEmbedding, vec);
                    return mapRow(rs, sim);
                },
                safeService.isEmpty() ? new Object[]{} : new Object[]{safeService}
        );
        List<IncidentMemory> sorted = new ArrayList<>(scored);
        sorted.sort(Comparator.comparingDouble(IncidentMemory::similarityScore).reversed());
        return sorted.subList(0, Math.min(safeK, sorted.size()));
    }

    @Override
    public List<IncidentMemory> listByService(String serviceName, boolean activeOnly) {
        String safeService = serviceName == null ? "" : serviceName.trim();
        StringBuilder sql = new StringBuilder("SELECT * FROM incident_memories WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (!safeService.isEmpty()) {
            sql.append(" AND service_name = ?");
            params.add(safeService);
        }
        if (activeOnly) {
            sql.append(" AND is_active = TRUE");
        }
        sql.append(" ORDER BY updated_at DESC");
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> mapRow(rs, 0.0), params.toArray());
    }

    @Override
    public void markSuperseded(String oldMemoryId, String newMemoryId) {
        jdbcTemplate.update(
                "UPDATE incident_memories SET is_active = FALSE, superseded_by = ?, updated_at = CURRENT_TIMESTAMP WHERE memory_id = ?",
                newMemoryId, oldMemoryId
        );
    }

    @Override
    public long countAll() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM incident_memories", Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public String backendMode() {
        return postgres ? "pgvector" : "h2-vector";
    }

    private IncidentMemory mapRow(ResultSet rs, double similarity) throws SQLException {
        return new IncidentMemory(
                rs.getString("memory_id"),
                rs.getString("service_name"),
                rs.getString("memory_type"),
                rs.getString("title"),
                rs.getString("content"),
                fromJsonMap(rs.getString("metadata_json")),
                rs.getString("superseded_by"),
                rs.getBoolean("is_active"),
                Math.round(similarity * 10000.0) / 10000.0,
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize memory JSON", ex);
        }
    }

    private Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private float[] fromJsonVector(String json) {
        if (json == null || json.isBlank()) {
            return new float[0];
        }
        try {
            return objectMapper.readValue(json, float[].class);
        } catch (Exception ex) {
            return new float[0];
        }
    }

    private Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.now() : ts.toInstant();
    }
}
