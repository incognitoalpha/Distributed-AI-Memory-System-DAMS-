package com.aimemory.retrieval.client;

import java.util.UUID;

/**
 * Canonical document representation indexed into Weaviate and OpenSearch.
 *
 * @author agent
 * @since 1.0.0
 */
public record MemoryDocument(
        UUID memoryId,
        UUID tenantId,
        UUID userId,
        String content,
        String memoryType,
        UUID sourceConversationId,
        int version,
        double importanceScore
) {
}
