package com.aimemory.memory.kafka;

import com.aimemory.memory.api.dto.MemoryCreateRequest;
import com.aimemory.memory.domain.enums.MemoryType;
import com.aimemory.memory.repository.MemoryRepository;
import com.aimemory.memory.service.MemoryWriteService;
import com.aimemory.shared.domain.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * Consumes memory creation requests produced by the agent service (memory extraction)
 * and persists them through the regular memory write path, which publishes
 * memory.ingested and triggers embedding + indexing.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class MemoryIngestionConsumer {

    private static final Logger log = LoggerFactory.getLogger(MemoryIngestionConsumer.class);

    private final MemoryWriteService writeService;
    private final MemoryRepository memoryRepository;

    public MemoryIngestionConsumer(
            MemoryWriteService writeService,
            MemoryRepository memoryRepository) {
        this.writeService = writeService;
        this.memoryRepository = memoryRepository;
    }

    /**
     * Handles memory.create.requested events from the agent service.
     */
    @KafkaListener(topics = "memory.create.requested", groupId = "memory-service-ingestion")
    public void handleMemoryCreateRequested(Map<String, Object> event) {
        String tenantIdRaw = asString(event.get("tenantId"));
        String userIdRaw = asString(event.get("userId"));
        String content = asString(event.get("content"));
        String memoryTypeRaw = asString(event.get("memoryType"));
        String conversationIdRaw = asString(event.get("sourceConversationId"));
        String sessionIdRaw = asString(event.get("sourceSessionId"));

        if (tenantIdRaw == null || userIdRaw == null || content == null || content.isBlank()) {
            log.warn("Skipping malformed memory.create.requested event");
            return;
        }

        try {
            UUID tenantId = UUID.fromString(tenantIdRaw);
            UUID userId = UUID.fromString(userIdRaw);
            UUID conversationId = conversationIdRaw != null
                    ? UUID.fromString(conversationIdRaw) : UUID.randomUUID();
            UUID sessionId = sessionIdRaw != null
                    ? UUID.fromString(sessionIdRaw) : conversationId;
            MemoryType memoryType = memoryTypeRaw != null
                    ? MemoryType.valueOf(memoryTypeRaw) : MemoryType.EPISODIC;

            TenantContext.set(tenantId, userId);
            try {
                if (memoryRepository.existsForConversation(tenantId, userId, content, conversationId)) {
                    log.debug("Skipping duplicate memory for conversationId={}", conversationId);
                    return;
                }
                MemoryCreateRequest request = new MemoryCreateRequest(
                        content, memoryType, conversationId, sessionId);
                writeService.create(request, tenantId, userId);
                log.info("Ingested extracted memory for tenantId={}, userId={}, conversationId={}",
                        tenantId, userId, conversationId);
            } finally {
                TenantContext.clear();
            }
        } catch (Exception e) {
            log.error("Failed to ingest memory from event: {}", e.getMessage(), e);
        }
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : null;
    }
}
