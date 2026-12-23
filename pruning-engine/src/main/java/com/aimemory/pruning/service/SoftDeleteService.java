package com.aimemory.pruning.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Handles soft-delete operations for memories.
 * Sets softDeleted=true, softDeletedAt, and hardDeleteEligibleAt, and stages
 * a HARD_DELETE entry in pruning_queue.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class SoftDeleteService {

    private static final Logger log = LoggerFactory.getLogger(SoftDeleteService.class);

    private final int holdDays;
    private final JdbcTemplate jdbcTemplate;

    /**
     * Unit-test constructor without database access.
     */
    public SoftDeleteService(int holdDays) {
        this(holdDays, null);
    }

    @Autowired
    public SoftDeleteService(
            @Value("${pruning.hold-days:30}") int holdDays,
            JdbcTemplate jdbcTemplate) {
        this.holdDays = holdDays;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Soft-deletes a memory, making it invisible to retrieval but retainable.
     *
     * @param memoryId the memory ID to soft-delete
     * @return true if successful
     */
    @Transactional
    public boolean softDelete(UUID memoryId) {
        if (jdbcTemplate == null) {
            log.info("Soft-deleting memory (no database configured): memoryId={}", memoryId);
            return true;
        }
        List<UUID> tenantIds = jdbcTemplate.query(
                "SELECT tenant_id FROM memories WHERE memory_id = ? AND soft_deleted = false",
                (rs, rowNum) -> UUID.fromString(rs.getString("tenant_id")),
                memoryId);
        if (tenantIds.isEmpty()) {
            log.debug("No active memory found for memoryId={}", memoryId);
            return false;
        }
        return softDelete(memoryId, tenantIds.get(0));
    }

    /**
     * Soft-deletes a memory within a known tenant.
     */
    @Transactional
    public boolean softDelete(UUID memoryId, UUID tenantId) {
        if (jdbcTemplate == null) {
            log.info("Soft-deleting memory (no database configured): memoryId={}", memoryId);
            return true;
        }
        Instant now = Instant.now();
        Instant hardDeleteEligible = now.plusSeconds((long) holdDays * 24 * 60 * 60);

        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());

        int updated = jdbcTemplate.update(
                "UPDATE memories SET soft_deleted = true, soft_deleted_at = ?, "
                        + "hard_delete_eligible_at = ?, updated_at = NOW() "
                        + "WHERE memory_id = ? AND tenant_id = ? AND soft_deleted = false",
                Timestamp.from(now), Timestamp.from(hardDeleteEligible), memoryId, tenantId);

        if (updated == 0) {
            log.debug("Memory not updated (not found or already deleted): memoryId={}", memoryId);
            return false;
        }

        jdbcTemplate.update(
                "INSERT INTO pruning_queue (memory_id, tenant_id, user_id, pruning_type, "
                        + "importance_score, reason, scheduled_for) "
                        + "SELECT memory_id, tenant_id, user_id, 'HARD_DELETE', importance_score, "
                        + "'Automated pruning', ? FROM memories WHERE memory_id = ? AND tenant_id = ?",
                Timestamp.from(hardDeleteEligible), memoryId, tenantId);

        log.info("Memory soft-deleted: memoryId={}, hard-delete eligible at={}",
                memoryId, hardDeleteEligible);
        return true;
    }

    /**
     * Batch soft-deletes multiple memories.
     *
     * @param memoryIds list of memory IDs
     * @return number of memories soft-deleted
     */
    @Transactional
    public int softDeleteBatch(List<UUID> memoryIds) {
        if (memoryIds == null || memoryIds.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        for (UUID memoryId : memoryIds) {
            if (softDelete(memoryId)) {
                deleted++;
            }
        }
        log.info("Batch soft-delete complete: {}/{} memories deleted", deleted, memoryIds.size());
        return deleted;
    }

    /**
     * Batch soft-deletes multiple memories belonging to a tenant.
     */
    @Transactional
    public int softDeleteBatch(List<UUID> memoryIds, UUID tenantId) {
        if (memoryIds == null || memoryIds.isEmpty()) {
            return 0;
        }
        log.info("Batch soft-deleting {} memories for tenantId={}", memoryIds.size(), tenantId);
        int deleted = 0;
        for (UUID memoryId : memoryIds) {
            if (softDelete(memoryId, tenantId)) {
                deleted++;
            }
        }
        log.info("Batch soft-delete complete: {}/{} memories deleted", deleted, memoryIds.size());
        return deleted;
    }

    /**
     * Hard-deletes memories whose 30-day hold has expired.
     *
     * @return number of memories permanently deleted
     */
    @Transactional
    public int hardDeleteEligible() {
        if (jdbcTemplate == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "DELETE FROM memories WHERE soft_deleted = true "
                        + "AND hard_delete_eligible_at IS NOT NULL AND hard_delete_eligible_at < NOW()");
    }

    public int getHoldDays() {
        return holdDays;
    }
}
