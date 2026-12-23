package com.aimemory.ranking.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Persists importance scores and retrieval counters to the memories table.
 *
 * @author agent
 * @since 1.0.0
 */
@Repository
public class MemoryScoreRepository {

    private final JdbcTemplate jdbcTemplate;

    public MemoryScoreRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Updates the importance score for a memory.
     */
    @Transactional
    public void updateImportance(UUID memoryId, UUID tenantId, double score) {
        setTenantContext(tenantId);
        jdbcTemplate.update(
                "UPDATE memories SET importance_score = ?, updated_at = NOW() "
                        + "WHERE memory_id = ? AND tenant_id = ? AND soft_deleted = false",
                score, memoryId, tenantId);
    }

    /**
     * Loads the fields needed to recompute importance after a retrieval.
     */
    @Transactional(readOnly = true)
    public MemorySnapshot findMemory(UUID memoryId, UUID tenantId) {
        setTenantContext(tenantId);
        return jdbcTemplate.query(
                "SELECT memory_id, content, created_at, retrieval_count, importance_score "
                        + "FROM memories WHERE memory_id = ? AND tenant_id = ? AND soft_deleted = false",
                rs -> {
                    if (!rs.next()) {
                        return null;
                    }
                    Instant createdAt = rs.getTimestamp("created_at") != null
                            ? rs.getTimestamp("created_at").toInstant() : Instant.now();
                    return new MemorySnapshot(
                            UUID.fromString(rs.getString("memory_id")),
                            rs.getString("content"),
                            createdAt,
                            rs.getLong("retrieval_count"),
                            rs.getDouble("importance_score"));
                },
                memoryId, tenantId);
    }

    /**
     * Atomically increments the retrieval counter and last_retrieved_at, returning the
     * updated snapshot (or null when the memory does not exist / is soft-deleted).
     */
    @Transactional
    public MemorySnapshot incrementRetrieval(UUID memoryId, UUID tenantId) {
        setTenantContext(tenantId);
        return jdbcTemplate.query(
                "UPDATE memories SET retrieval_count = retrieval_count + 1, "
                        + "last_retrieved_at = NOW(), updated_at = NOW() "
                        + "WHERE memory_id = ? AND tenant_id = ? AND soft_deleted = false "
                        + "RETURNING memory_id, content, created_at, retrieval_count, importance_score",
                rs -> {
                    if (!rs.next()) {
                        return null;
                    }
                    Instant createdAt = rs.getTimestamp("created_at") != null
                            ? rs.getTimestamp("created_at").toInstant() : Instant.now();
                    return new MemorySnapshot(
                            UUID.fromString(rs.getString("memory_id")),
                            rs.getString("content"),
                            createdAt,
                            rs.getLong("retrieval_count"),
                            rs.getDouble("importance_score"));
                },
                memoryId, tenantId);
    }

    private void setTenantContext(UUID tenantId) {
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());
    }

    public record MemorySnapshot(
            UUID memoryId,
            String content,
            Instant createdAt,
            long retrievalCount,
            double importanceScore
    ) {
    }
}
