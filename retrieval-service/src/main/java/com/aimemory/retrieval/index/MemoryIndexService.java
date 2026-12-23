package com.aimemory.retrieval.index;

import com.aimemory.retrieval.client.MemoryDocument;
import com.aimemory.retrieval.client.OpenSearchClient;
import com.aimemory.retrieval.client.WeaviateClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Keeps Weaviate and OpenSearch in sync with the primary memory store.
 * Loads the canonical memory row and indexes it into both search stores.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class MemoryIndexService {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexService.class);

    private final WeaviateClient weaviateClient;
    private final OpenSearchClient openSearchClient;
    private final JdbcTemplate jdbcTemplate;

    public MemoryIndexService(
            WeaviateClient weaviateClient,
            OpenSearchClient openSearchClient,
            JdbcTemplate jdbcTemplate) {
        this.weaviateClient = weaviateClient;
        this.openSearchClient = openSearchClient;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Indexes a memory into Weaviate and OpenSearch using the supplied embedding vector.
     */
    @Transactional
    public void indexMemory(
            UUID memoryId,
            UUID tenantId,
            List<Double> vector,
            String modelName,
            String modelVersion) {
        if (memoryId == null || tenantId == null || vector == null || vector.isEmpty()) {
            log.warn("Skipping index: invalid embedding.completed payload for memoryId={}", memoryId);
            return;
        }
        try {
            setTenantContext(tenantId);

            IndexedMemory indexed = jdbcTemplate.query(
                    "SELECT memory_id, tenant_id, user_id, content, memory_type, "
                            + "source_conversation_id, version, importance_score, soft_deleted "
                            + "FROM memories WHERE memory_id = ? AND tenant_id = ?",
                    rs -> {
                        if (!rs.next()) {
                            return null;
                        }
                        UUID conversationId = rs.getString("source_conversation_id") != null
                                ? UUID.fromString(rs.getString("source_conversation_id")) : null;
                        MemoryDocument doc = new MemoryDocument(
                                UUID.fromString(rs.getString("memory_id")),
                                UUID.fromString(rs.getString("tenant_id")),
                                UUID.fromString(rs.getString("user_id")),
                                rs.getString("content"),
                                rs.getString("memory_type"),
                                conversationId,
                                rs.getInt("version"),
                                rs.getDouble("importance_score")
                        );
                        return new IndexedMemory(doc, rs.getBoolean("soft_deleted"));
                    },
                    memoryId, tenantId);

            if (indexed == null) {
                log.warn("Memory row not found for indexing: memoryId={}", memoryId);
                return;
            }
            if (indexed.softDeleted()) {
                log.info("Memory {} is soft-deleted; removing from search indexes", memoryId);
                weaviateClient.deleteById(memoryId);
                openSearchClient.deleteById(memoryId);
                return;
            }

            boolean vectorStored = weaviateClient.upsert(indexed.document(), vector);
            boolean searchStored = openSearchClient.index(indexed.document());
            log.info("Indexed memoryId={} vectorStore={} searchStore={} dimension={}",
                    memoryId, vectorStored, searchStored, vector.size());

            String fullVersion = buildModelVersion(modelName, modelVersion);
            if (fullVersion != null && !fullVersion.isBlank()) {
                jdbcTemplate.update(
                        "UPDATE memories SET embedding_model_version = ?, embedding_dimension = ? "
                                + "WHERE memory_id = ? AND tenant_id = ?",
                        fullVersion, vector.size(), memoryId, tenantId);
            }
        } catch (Exception e) {
            log.error("Failed to index memoryId={}: {}", memoryId, e.getMessage(), e);
        }
    }

    private static String buildModelVersion(String modelName, String modelVersion) {
        boolean hasName = modelName != null && !modelName.isBlank();
        boolean hasVersion = modelVersion != null && !modelVersion.isBlank();
        if (hasName && hasVersion) {
            return modelName + "-" + modelVersion;
        }
        return hasName ? modelName : (hasVersion ? modelVersion : null);
    }

    /**
     * Removes a single memory from both search stores.
     */
    public void deleteMemory(UUID memoryId) {
        boolean vectorDeleted = weaviateClient.deleteById(memoryId);
        boolean searchDeleted = openSearchClient.deleteById(memoryId);
        log.info("Deleted memoryId={} from indexes vectorStore={} searchStore={}",
                memoryId, vectorDeleted, searchDeleted);
    }

    /**
     * Removes all vectors of a user from Weaviate (GDPR erasure).
     */
    public void deleteUserVectors(UUID tenantId, UUID userId) {
        boolean vectorDeleted = weaviateClient.deleteByUser(tenantId, userId);
        log.info("Deleted user vectors tenantId={} userId={} vectorStore={}",
                tenantId, userId, vectorDeleted);
    }

    /**
     * Removes all documents of a user from OpenSearch (GDPR erasure).
     */
    public void deleteUserSearchDocuments(UUID tenantId, UUID userId) {
        boolean searchDeleted = openSearchClient.deleteByUser(tenantId, userId);
        log.info("Deleted user search documents tenantId={} userId={} searchStore={}",
                tenantId, userId, searchDeleted);
    }

    /**
     * Removes all memories of a user from both search stores (GDPR erasure).
     */
    public void deleteUserData(UUID tenantId, UUID userId) {
        deleteUserVectors(tenantId, userId);
        deleteUserSearchDocuments(tenantId, userId);
    }

    private void setTenantContext(UUID tenantId) {
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());
    }

    private record IndexedMemory(MemoryDocument document, boolean softDeleted) {
    }
}
