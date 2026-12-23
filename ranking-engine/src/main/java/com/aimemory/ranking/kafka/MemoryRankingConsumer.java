package com.aimemory.ranking.kafka;

import com.aimemory.ranking.repository.MemoryScoreRepository;
import com.aimemory.ranking.service.ImportanceScoringService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes memory events and recomputes importance scores.
 * Handles memory.ingested and memory.retrieved events.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class MemoryRankingConsumer {

    private static final Logger log = LoggerFactory.getLogger(MemoryRankingConsumer.class);

    private final ImportanceScoringService scoringService;
    private final MemoryScoreRepository scoreRepository;

    public MemoryRankingConsumer(
            ImportanceScoringService scoringService,
            MemoryScoreRepository scoreRepository) {
        this.scoringService = scoringService;
        this.scoreRepository = scoreRepository;
    }

    /**
     * Processes memory.ingested events - computes and persists initial importance score.
     */
    @KafkaListener(topics = "memory.ingested", groupId = "ranking-engine")
    public void handleMemoryIngested(Map<String, Object> event) {
        String memoryIdRaw = asString(event.get("memoryId"));
        String tenantIdRaw = asString(event.get("tenantId"));
        if (memoryIdRaw == null || tenantIdRaw == null) {
            log.warn("Skipping malformed memory.ingested event");
            return;
        }
        String createdAtStr = asString(event.get("createdAt"));
        if (createdAtStr == null) {
            createdAtStr = asString(event.get("timestamp"));
        }

        log.info("Computing importance for new memory: memoryId={}, tenantId={}", memoryIdRaw, tenantIdRaw);

        try {
            UUID memoryId = UUID.fromString(memoryIdRaw);
            UUID tenantId = UUID.fromString(tenantIdRaw);
            Instant createdAt = createdAtStr != null ? Instant.parse(createdAtStr) : Instant.now();
            String content = asString(event.get("content"));

            double score = scoringService.scoreWithDefaults(memoryId, createdAt, 0, content);
            scoreRepository.updateImportance(memoryId, tenantId, score);
            log.info("Persisted importance score for memoryId={}: score={}", memoryId, score);
        } catch (Exception e) {
            log.error("Failed to compute importance for memoryId={}", memoryIdRaw, e);
        }
    }

    /**
     * Processes memory.retrieved events - increments retrieval count and recomputes score.
     */
    @KafkaListener(topics = "memory.retrieved", groupId = "ranking-engine")
    public void handleMemoryRetrieved(Map<String, Object> event) {
        String memoryIdRaw = asString(event.get("memoryId"));
        String tenantIdRaw = asString(event.get("tenantId"));
        if (memoryIdRaw == null || tenantIdRaw == null) {
            log.warn("Skipping malformed memory.retrieved event");
            return;
        }

        log.debug("Updating retrieval count for memoryId={}, tenantId={}", memoryIdRaw, tenantIdRaw);

        try {
            UUID memoryId = UUID.fromString(memoryIdRaw);
            UUID tenantId = UUID.fromString(tenantIdRaw);
            MemoryScoreRepository.MemorySnapshot snapshot = scoreRepository.incrementRetrieval(memoryId, tenantId);
            if (snapshot == null) {
                log.debug("Memory not found for retrieval update: memoryId={}", memoryId);
                return;
            }
            double newScore = scoringService.scoreWithDefaults(
                    memoryId, snapshot.createdAt(), snapshot.retrievalCount(), snapshot.content());
            scoreRepository.updateImportance(memoryId, tenantId, newScore);
            log.debug("Updated retrieval count and score for memoryId={}: count={} score={}",
                    memoryId, snapshot.retrievalCount(), newScore);
        } catch (Exception e) {
            log.error("Failed to update retrieval count for memoryId={}", memoryIdRaw, e);
        }
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : null;
    }
}
