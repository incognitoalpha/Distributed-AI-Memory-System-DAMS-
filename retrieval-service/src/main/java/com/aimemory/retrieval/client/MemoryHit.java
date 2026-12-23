package com.aimemory.retrieval.client;

import java.util.UUID;

/**
 * Search result returned by the vector or keyword store.
 *
 * @author agent
 * @since 1.0.0
 */
public record MemoryHit(
        UUID memoryId,
        String content,
        double score,
        String memoryType,
        UUID sourceConversationId,
        int version,
        double importanceScore
) {
}
