package com.aimemory.pruning.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Executes pruning lifecycle operations on demand (REST trigger) or from the scheduler:
 * soft-deleting low-value memories, permanently removing memories whose hold expired,
 * and summarizing clusters into persisted semantic memories.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class PruningExecutionService {

    private static final Logger log = LoggerFactory.getLogger(PruningExecutionService.class);

    private final PruningDecisionService decisionService;
    private final SoftDeleteService softDeleteService;
    private final SummarizationService summarizationService;
    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;
    private final JdbcTemplate jdbcTemplate;

    public PruningExecutionService(
            PruningDecisionService decisionService,
            SoftDeleteService softDeleteService,
            SummarizationService summarizationService,
            KafkaTemplate<String, Map<String, Object>> kafkaTemplate,
            JdbcTemplate jdbcTemplate) {
        this.decisionService = decisionService;
        this.softDeleteService = softDeleteService;
        this.summarizationService = summarizationService;
        this.kafkaTemplate = kafkaTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Runs the pruning decision + soft-delete flow. When {@code onlyTenantId} is non-null
     * only that tenant is processed; otherwise all tenants with active memories are scanned.
     */
    public PruneRunResult runPruning(UUID onlyTenantId) {
        Instant startedAt = Instant.now();
        List<UUID> tenants = onlyTenantId != null
                ? List.of(onlyTenantId)
                : decisionService.findAllTenantIds();

        int totalCandidates = 0;
        int totalPruned = 0;
        for (UUID tenantId : tenants) {
            List<UUID> candidates = decisionService.findPruningCandidates(tenantId);
            if (candidates.isEmpty()) {
                continue;
            }
            log.info("Processing {} pruning candidates for tenantId={}", candidates.size(), tenantId);
            totalCandidates += candidates.size();
            int pruned = softDeleteService.softDeleteBatch(candidates, tenantId);
            totalPruned += pruned;

            for (UUID memoryId : candidates) {
                publishPrunedEvent(memoryId, tenantId, null);
            }
        }

        log.info("Pruning run complete: tenants={}, candidates={}, pruned={}",
                tenants.size(), totalCandidates, totalPruned);
        return new PruneRunResult(tenants.size(), totalCandidates, totalPruned, startedAt, Instant.now());
    }

    /**
     * Permanently deletes soft-deleted memories whose hold period has elapsed.
     */
    public HardDeleteResult runHardDelete() {
        Instant startedAt = Instant.now();
        int deleted = softDeleteService.hardDeleteEligible();
        log.info("Hard-delete run complete: {} memories permanently deleted", deleted);
        return new HardDeleteResult(deleted, startedAt, Instant.now());
    }

    /**
     * Soft-deletes a single memory within a tenant and publishes the memory.pruned event.
     */
    public SoftDeleteResult softDeleteMemory(UUID memoryId, UUID tenantId) {
        boolean deleted = softDeleteService.softDelete(memoryId, tenantId);
        if (deleted) {
            publishPrunedEvent(memoryId, tenantId, null);
        }
        return new SoftDeleteResult(memoryId, tenantId, deleted);
    }

    /**
     * Loads the requested memories for a tenant, generates a deterministic summary, and
     * persists it as a new SEMANTIC memory. Optionally soft-deletes the source memories
     * afterwards (after the summary has been persisted).
     */
    @Transactional
    public SummarizeResult summarizeMemories(
            List<UUID> memoryIds,
            UUID tenantId,
            UUID userId,
            UUID sourceConversationId,
            boolean pruneSources) {
        if (memoryIds == null || memoryIds.isEmpty()) {
            throw new IllegalArgumentException("At least one memoryId is required");
        }
        if (tenantId == null || userId == null) {
            throw new IllegalArgumentException("tenantId and userId are required");
        }

        setTenantContext(tenantId);
        String placeholders = String.join(",", java.util.Collections.nCopies(memoryIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.addAll(memoryIds);

        List<SummarizationService.MemoryContent> memories = jdbcTemplate.query(
                "SELECT memory_id, content FROM memories WHERE tenant_id = ? "
                        + "AND soft_deleted = false AND memory_id IN (" + placeholders + ") "
                        + "ORDER BY memory_id",
                (rs, rowNum) -> new SummarizationService.MemoryContent(
                        UUID.fromString(rs.getString("memory_id")),
                        rs.getString("content")),
                params.toArray());

        if (memories.isEmpty()) {
            throw new IllegalArgumentException("No active memories found for the supplied IDs in this tenant");
        }

        UUID conversationId = sourceConversationId;
        if (conversationId == null) {
            // Preserve provenance from the first source memory when not supplied.
            List<UUID> conversationIds = jdbcTemplate.query(
                    "SELECT source_conversation_id FROM memories WHERE memory_id = ? AND tenant_id = ?",
                    (rs, rowNum) -> UUID.fromString(rs.getString("source_conversation_id")),
                    memories.get(0).memoryId(), tenantId);
            if (!conversationIds.isEmpty()) {
                conversationId = conversationIds.get(0);
            }
        }

        SummarizationService.SummaryResult summaryResult =
                summarizationService.summarizeAndPersist(memories, tenantId, userId, conversationId);

        int prunedSources = 0;
        if (pruneSources) {
            List<UUID> sourceIds = memories.stream().map(SummarizationService.MemoryContent::memoryId).toList();
            prunedSources = softDeleteService.softDeleteBatch(sourceIds, tenantId);
            for (UUID sourceId : sourceIds) {
                publishPrunedEvent(sourceId, tenantId, userId);
            }
        }

        return new SummarizeResult(
                summaryResult.memoryId(),
                summaryResult.summary(),
                summaryResult.sourceMemoryCount(),
                prunedSources,
                conversationId);
    }

    /**
     * Returns configuration and queue/memory counts for dashboards and smoke checks.
     */
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("importanceThreshold", decisionService.getImportanceThreshold());
        status.put("inactivityDays", decisionService.getInactivityDays());
        status.put("holdDays", softDeleteService.getHoldDays());
        status.put("pendingPruningQueue", safeCount(
                "SELECT COUNT(*) FROM pruning_queue WHERE processed = false"));
        status.put("softDeletedMemories", safeCount(
                "SELECT COUNT(*) FROM memories WHERE soft_deleted = true"));
        status.put("hardDeleteEligible", safeCount(
                "SELECT COUNT(*) FROM memories WHERE soft_deleted = true "
                        + "AND hard_delete_eligible_at IS NOT NULL AND hard_delete_eligible_at < NOW()"));
        status.put("activeMemories", safeCount(
                "SELECT COUNT(*) FROM memories WHERE soft_deleted = false"));
        status.put("timestamp", Instant.now().toString());
        return status;
    }

    private long safeCount(String sql) {
        try {
            Long value = jdbcTemplate.queryForObject(sql, Long.class);
            return value != null ? value : 0L;
        } catch (Exception e) {
            log.debug("Count query failed ({}): {}", sql, e.getMessage());
            return 0L;
        }
    }

    private void setTenantContext(UUID tenantId) {
        try {
            jdbcTemplate.queryForObject(
                    "SELECT set_config('app.current_tenant_id', ?, true)",
                    String.class,
                    tenantId.toString());
        } catch (Exception e) {
            log.debug("Unable to set tenant context: {}", e.getMessage());
        }
    }

    private void publishPrunedEvent(UUID memoryId, UUID tenantId, UUID userId) {
        Map<String, Object> event = new HashMap<>();
        event.put("eventType", "MEMORY_PRUNED");
        event.put("memoryId", memoryId.toString());
        event.put("tenantId", tenantId.toString());
        event.put("userId", userId != null ? userId.toString() : null);
        event.put("timestamp", Instant.now().toString());

        try {
            var future = kafkaTemplate.send("memory.pruned", memoryId.toString(), event);
            if (future != null) {
                future.whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to publish memory.pruned event for memoryId={}", memoryId, ex);
                    }
                });
            }
        } catch (Exception e) {
            log.error("Failed to enqueue memory.pruned event for memoryId={}", memoryId, e);
        }
    }

    public record PruneRunResult(
            int tenantsProcessed,
            int candidates,
            int pruned,
            Instant startedAt,
            Instant completedAt
    ) {}

    public record HardDeleteResult(int deleted, Instant startedAt, Instant completedAt) {}

    public record SoftDeleteResult(UUID memoryId, UUID tenantId, boolean deleted) {}

    public record SummarizeResult(
            UUID memoryId,
            String summary,
            int sourceMemoryCount,
            int prunedSourceCount,
            UUID sourceConversationId
    ) {}
}
