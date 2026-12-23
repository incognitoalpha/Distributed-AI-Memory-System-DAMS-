package com.aimemory.embedding.kafka;

import com.aimemory.embedding.service.EmbeddingGenerationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Bridges memory lifecycle events to the embedding pipeline.
 * Listens for memory.ingested and memory.versioned events and generates
 * embeddings for the memory content, publishing embedding.completed.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class MemoryEventEmbeddingConsumer {

    private static final Logger log = LoggerFactory.getLogger(MemoryEventEmbeddingConsumer.class);

    private final EmbeddingGenerationService generationService;
    private final EmbeddingEventPublisher eventPublisher;

    public MemoryEventEmbeddingConsumer(
            EmbeddingGenerationService generationService,
            EmbeddingEventPublisher eventPublisher) {
        this.generationService = generationService;
        this.eventPublisher = eventPublisher;
    }

    @KafkaListener(topics = "memory.ingested", groupId = "embedding-service")
    public void handleMemoryIngested(Map<String, Object> event) {
        process(event);
    }

    @KafkaListener(topics = "memory.versioned", groupId = "embedding-service")
    public void handleMemoryVersioned(Map<String, Object> event) {
        process(event);
    }

    private void process(Map<String, Object> event) {
        String memoryId = asString(event.get("memoryId"));
        String tenantId = asString(event.get("tenantId"));
        String userId = asString(event.get("userId"));
        String content = asString(event.get("content"));

        if (memoryId == null || tenantId == null || userId == null || content == null || content.isBlank()) {
            log.warn("Skipping malformed memory event: memoryId={}", memoryId);
            return;
        }

        log.info("Generating embedding for memory event: memoryId={}", memoryId);
        try {
            EmbeddingGenerationService.EmbeddingResult result = generationService.generateEmbedding(content);
            eventPublisher.publishEmbeddingCompleted(
                    memoryId,
                    tenantId,
                    userId,
                    result.vector(),
                    result.modelName(),
                    result.modelVersion(),
                    result.dimension(),
                    result.success()
            );
        } catch (Exception e) {
            log.error("Embedding generation failed for memoryId={}", memoryId, e);
            eventPublisher.publishEmbeddingFailed(memoryId, tenantId);
        }
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : null;
    }
}
