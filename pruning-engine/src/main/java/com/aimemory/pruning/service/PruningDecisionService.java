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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Determines which memories are candidates for pruning.
 * Selects memories with low importance score and no recent retrieval.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class PruningDecisionService {

    private static final Logger log = LoggerFactory.getLogger(PruningDecisionService.class);

    private final double importanceThreshold;
    private final int inactivityDays;
    private final JdbcTemplate jdbcTemplate;

    /**
     * Unit-test constructor without database access.
     */
    public PruningDecisionService(double importanceThreshold, int inactivityDays) {
        this(importanceThreshold, inactivityDays, null);
    }

    @Autowired
    public PruningDecisionService(
            @Value("${pruning.importance-threshold:0.15}") double importanceThreshold,
            @Value("${pruning.inactivity-days:90}") int inactivityDays,
            JdbcTemplate jdbcTemplate) {
        this.importanceThreshold = importanceThreshold;
        this.inactivityDays = inactivityDays;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Identifies memories eligible for pruning.
     *
     * @param tenantId the tenant ID
     * @return list of memory IDs eligible for pruning
     */
    @Transactional(readOnly = true)
    public List<UUID> findPruningCandidates(UUID tenantId) {
        log.info("Finding pruning candidates for tenantId={}, threshold={}, inactivity={} days",
                tenantId, importanceThreshold, inactivityDays);

        if (jdbcTemplate == null) {
            return List.of();
        }

        Instant cutoffDate = Instant.now().minusSeconds((long) inactivityDays * 24 * 60 * 60);
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());

        List<UUID> candidates = jdbcTemplate.query(
                "SELECT memory_id FROM memories WHERE tenant_id = ? "
                        + "AND importance_score < ? AND soft_deleted = false "
                        + "AND COALESCE(last_retrieved_at, created_at) < ?",
                (rs, rowNum) -> UUID.fromString(rs.getString("memory_id")),
                tenantId, importanceThreshold, Timestamp.from(cutoffDate));

        log.info("Found {} pruning candidates for tenantId={}", candidates.size(), tenantId);
        return candidates;
    }

    /**
     * Lists all tenants that currently have active memories.
     */
    @Transactional(readOnly = true)
    public List<UUID> findAllTenantIds() {
        if (jdbcTemplate == null) {
            return List.of();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT DISTINCT tenant_id FROM memories WHERE soft_deleted = false",
                (rs, rowNum) -> UUID.fromString(rs.getString("tenant_id"))));
    }

    /**
     * Checks if a memory should be pruned based on criteria.
     */
    public boolean shouldPrune(double importanceScore, Instant lastRetrievedAt) {
        // Check importance threshold
        if (importanceScore >= importanceThreshold) {
            return false;
        }

        // Check inactivity
        if (lastRetrievedAt != null) {
            long daysSinceRetrieval = (Instant.now().getEpochSecond() - lastRetrievedAt.getEpochSecond()) / (24 * 60 * 60);
            if (daysSinceRetrieval < inactivityDays) {
                return false;
            }
        }

        return true;
    }

    public double getImportanceThreshold() {
        return importanceThreshold;
    }

    public int getInactivityDays() {
        return inactivityDays;
    }
}
