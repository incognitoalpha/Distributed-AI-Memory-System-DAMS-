package com.aimemory.retrieval.kafka;

import com.aimemory.retrieval.index.MemoryIndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes embedding and deletion events to keep Weaviate and OpenSearch in sync.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class MemoryIndexConsumer {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexConsumer.class);

    private final MemoryIndexService indexService;

    public MemoryIndexConsumer(MemoryIndexService indexService) {
        this.indexService = indexService;
    }

    /**
     * Indexes a memory once its embedding has been generated.
     */
    @KafkaListener(topics = "embedding.completed", groupId = "retrieval-indexer")
    public void handleEmbeddingCompleted(Map<String, Object> event) {
        String memoryIdRaw = asString(event.get("memoryId"));
        String tenantIdRaw = asString(event.get("tenantId"));
        Object successRaw = event.get("success");
        boolean success = !(successRaw instanceof Boolean) || (Boolean) successRaw;

        if (!success || memoryIdRaw == null || tenantIdRaw == null) {
            log.debug("Skipping embedding.completed event: memoryId={} success={}", memoryIdRaw, success);
            return;
        }
        List<Double> vector = toVector(event.get("vector"));
        if (vector.isEmpty()) {
            log.warn("embedding.completed has empty vector for memoryId={}", memoryIdRaw);
            return;
        }
        try {
            indexService.indexMemory(
                    UUID.fromString(memoryIdRaw),
                    UUID.fromString(tenantIdRaw),
                    vector,
                    asString(event.get("modelName")),
                    asString(event.get("modelVersion")));
        } catch (Exception e) {
            log.error("Failed to process embedding.completed for memoryId={}: {}", memoryIdRaw, e.getMessage(), e);
        }
    }

    /**
     * Removes pruned memories from the search indexes.
     */
    @KafkaListener(topics = "memory.pruned", groupId = "retrieval-indexer")
    public void handleMemoryPruned(Map<String, Object> event) {
        String memoryIdRaw = asString(event.get("memoryId"));
        if (memoryIdRaw == null) {
            return;
        }
        try {
            indexService.deleteMemory(UUID.fromString(memoryIdRaw));
        } catch (Exception e) {
            log.error("Failed to process memory.pruned for memoryId={}: {}", memoryIdRaw, e.getMessage(), e);
        }
    }

    /**
     * Removes all user vectors from Weaviate on GDPR erasure.
     */
    @KafkaListener(topics = "compliance.vector-deletion", groupId = "retrieval-indexer")
    public void handleVectorDeletion(Map<String, Object> event) {
        deleteUser(event, indexService::deleteUserVectors, "vector");
    }

    /**
     * Removes all user documents from OpenSearch on GDPR erasure.
     */
    @KafkaListener(topics = "compliance.search-deletion", groupId = "retrieval-indexer")
    public void handleSearchDeletion(Map<String, Object> event) {
        deleteUser(event, indexService::deleteUserSearchDocuments, "search");
    }

    private void deleteUser(
            Map<String, Object> event,
            java.util.function.BiConsumer<UUID, UUID> deleteAction,
            String storeName) {
        String tenantIdRaw = asString(event.get("tenantId"));
        String userIdRaw = asString(event.get("userId"));
        if (tenantIdRaw == null || userIdRaw == null) {
            return;
        }
        try {
            deleteAction.accept(UUID.fromString(tenantIdRaw), UUID.fromString(userIdRaw));
        } catch (Exception e) {
            log.error("Failed to process compliance deletion for store={} userId={}: {}",
                    storeName, userIdRaw, e.getMessage(), e);
        }
    }

    private static List<Double> toVector(Object raw) {
        List<Double> vector = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object value : list) {
                if (value instanceof Number number) {
                    vector.add(number.doubleValue());
                }
            }
        }
        return vector;
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : null;
    }
}
