package com.aimemory.retrieval.kafka;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Publishes retrieval feedback events consumed by the ranking engine.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class MemoryEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(MemoryEventPublisher.class);

    private static final String TOPIC_MEMORY_RETRIEVED = "memory.retrieved";

    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;

    public MemoryEventPublisher(KafkaTemplate<String, Map<String, Object>> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    /**
     * Publishes a memory.retrieved event for a memory returned by the retrieval pipeline.
     */
    public void publishMemoryRetrieved(UUID memoryId, UUID tenantId, UUID userId) {
        Map<String, Object> event = new HashMap<>();
        event.put("eventType", "MEMORY_RETRIEVED");
        event.put("memoryId", memoryId.toString());
        event.put("tenantId", tenantId.toString());
        event.put("userId", userId.toString());
        event.put("timestamp", Instant.now().toString());

        try {
            kafkaTemplate.send(TOPIC_MEMORY_RETRIEVED, memoryId.toString(), event)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.error("Failed to publish memory.retrieved for memoryId={}", memoryId, ex);
                        }
                    });
        } catch (Exception e) {
            log.error("Failed to enqueue memory.retrieved for memoryId={}", memoryId, e);
        }
    }
}
