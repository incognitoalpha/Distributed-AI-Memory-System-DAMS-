package com.aimemory.memory.service;

import com.aimemory.memory.domain.Memory;
import com.aimemory.memory.domain.MemoryConflict;
import com.aimemory.memory.domain.enums.ConflictResolutionStrategy;
import com.aimemory.memory.repository.MemoryConflictRepository;
import com.aimemory.memory.repository.MemoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Service for detecting and resolving memory conflicts.
 * Detects contradictions via content similarity.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class ConflictResolutionService {

    private static final Logger log = LoggerFactory.getLogger(ConflictResolutionService.class);

    @Value("${memory.conflict.similarity-threshold:0.85}")
    private double similarityThreshold;

    @Value("${memory.conflict.resolution-strategy:LATEST_WINS}")
    private ConflictResolutionStrategy defaultStrategy;

    private final MemoryRepository memoryRepository;
    private final MemoryConflictRepository conflictRepository;

    public ConflictResolutionService(
            MemoryRepository memoryRepository,
            MemoryConflictRepository conflictRepository) {
        this.memoryRepository = memoryRepository;
        this.conflictRepository = conflictRepository;
    }

    /**
     * Detects potential conflicts with existing memories and creates conflict records.
     *
     * @param memory the new memory to check for conflicts
     */
    @Transactional
    public void detectAndCreateConflict(Memory memory) {
        log.debug("Checking for conflicts with memoryId={}", memory.getMemoryId());

        List<Memory> existingMemories = memoryRepository.findByTenantIdAndUserId(
                memory.getTenantId(),
                memory.getUserId()
        );

        java.util.Set<String> newWords = significantWords(memory.getContent());
        boolean newHasNegation = memory.getContent() != null
                && containsNegation(memory.getContent().toLowerCase());

        for (Memory existing : existingMemories) {
            if (existing.getMemoryId().equals(memory.getMemoryId())) {
                continue;
            }

            double similarity = contradictionSimilarity(
                    existing.getContent(), newWords, newHasNegation);
            if (similarity > 0.0) {
                createConflictRecord(memory, existing, similarity);
            }
        }
    }

    /**
     * Returns a similarity score (Jaccard over significant words) when the two contents
     * look contradictory (share at least three significant words and at least one contains
     * a negation), or 0.0 when they are not considered contradictory.
     */
    private double contradictionSimilarity(
            String content, java.util.Set<String> newWords, boolean newHasNegation) {
        if (content == null || newWords.isEmpty()) {
            return 0.0;
        }
        String lower = content.toLowerCase();
        if (!newHasNegation && !containsNegation(lower)) {
            return 0.0;
        }

        java.util.Set<String> existingWords = significantWords(content);
        java.util.Set<String> shared = new java.util.HashSet<>(existingWords);
        shared.retainAll(newWords);
        if (shared.size() < 3) {
            return 0.0;
        }

        java.util.Set<String> union = new java.util.HashSet<>(existingWords);
        union.addAll(newWords);
        return union.isEmpty() ? 0.0 : (double) shared.size() / union.size();
    }

    private static java.util.Set<String> significantWords(String content) {
        java.util.Set<String> words = new java.util.HashSet<>();
        if (content == null) {
            return words;
        }
        for (String word : content.toLowerCase().split("\\W+")) {
            if (word.length() > 4) {
                words.add(word);
            }
        }
        return words;
    }

    private static final java.util.regex.Pattern NEGATION_PATTERN = java.util.regex.Pattern.compile(
            "\\b(?:not|never|no|none|nothing|nobody|nowhere|neither|nor|cannot|"
                    + "don't|doesn't|didn't|won't|wouldn't|can't|couldn't|shouldn't|"
                    + "isn't|aren't|wasn't|weren't|hasn't|haven't|hadn't)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private boolean containsNegation(String lowerContent) {
        return NEGATION_PATTERN.matcher(lowerContent).find();
    }

    private void createConflictRecord(Memory memory, Memory existing, double similarityScore) {
        boolean exists = conflictRepository.existsByOldMemoryIdAndNewMemoryId(
                existing.getMemoryId(), memory.getMemoryId());

        if (exists) {
            return;
        }

        MemoryConflict conflict = new MemoryConflict();
        conflict.setTenantId(memory.getTenantId());
        conflict.setOldMemoryId(existing.getMemoryId());
        conflict.setNewMemoryId(memory.getMemoryId());
        conflict.setSimilarityScore(similarityScore);
        conflict.setResolutionStrategy(defaultStrategy);
        conflict.setResolved(false);

        conflictRepository.save(conflict);

        log.info("Conflict detected between memoryId={} and memoryId={}",
                existing.getMemoryId(), memory.getMemoryId());
    }

    /**
     * Resolves a conflict using the configured strategy.
     *
     * @param conflictId the conflict ID
     * @return the ID of the memory that should be kept
     */
    @Transactional
    public UUID resolveConflict(UUID conflictId) {
        MemoryConflict conflict = conflictRepository.findById(conflictId)
                .orElseThrow(() -> new IllegalArgumentException("Conflict not found: " + conflictId));

        if (conflict.isResolved()) {
            throw new IllegalArgumentException("Conflict already resolved");
        }

        UUID keepMemoryId;

        if (conflict.getResolutionStrategy() == ConflictResolutionStrategy.LATEST_WINS) {
            // Keep the newer memory (newMemoryId)
            keepMemoryId = conflict.getNewMemoryId();

            // Soft-delete the old memory
            memoryRepository.findById(conflict.getOldMemoryId()).ifPresent(m -> {
                java.time.Instant now = java.time.Instant.now();
                m.setSoftDeleted(true);
                m.setSoftDeletedAt(now);
                m.setHardDeleteEligibleAt(now.plusSeconds(30L * 24 * 60 * 60));
                memoryRepository.save(m);
            });
        } else {
            keepMemoryId = conflict.getOldMemoryId();
        }

        conflict.setResolved(true);
        conflictRepository.save(conflict);

        log.info("Conflict {} resolved, keeping memoryId={}", conflictId, keepMemoryId);
        return keepMemoryId;
    }
}