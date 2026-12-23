package com.aimemory.compliance.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Service for exporting user data in JSON format for GDPR compliance.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class DataExportService {

    private static final Logger log = LoggerFactory.getLogger(DataExportService.class);

    private final JdbcTemplate jdbcTemplate;

    /**
     * Unit-test constructor without database access.
     */
    public DataExportService() {
        this(null);
    }

    @Autowired
    public DataExportService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Exports all data for a user in JSON format.
     *
     * @param tenantId the tenant ID
     * @param userId the user ID
     * @return export data as Map (can be serialized to JSON)
     */
    @Transactional(readOnly = true)
    public Map<String, Object> exportUserData(UUID tenantId, UUID userId) {
        log.info("Exporting data for tenantId={}, userId={}", tenantId, userId);

        List<Map<String, Object>> memories = List.of();
        List<Map<String, Object>> versions = List.of();
        List<Map<String, Object>> conflicts = List.of();
        List<Map<String, Object>> auditEvents = List.of();

        if (jdbcTemplate != null) {
            jdbcTemplate.queryForObject(
                    "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());

            memories = jdbcTemplate.query(
                    "SELECT memory_id, content, memory_type, source_conversation_id, source_session_id, "
                            + "version, importance_score, retrieval_count, soft_deleted, created_at, updated_at "
                            + "FROM memories WHERE tenant_id = ? AND user_id = ? ORDER BY created_at DESC",
                    (rs, rowNum) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("memoryId", rs.getString("memory_id"));
                        row.put("content", rs.getString("content"));
                        row.put("memoryType", rs.getString("memory_type"));
                        row.put("sourceConversationId", rs.getString("source_conversation_id"));
                        row.put("sourceSessionId", rs.getString("source_session_id"));
                        row.put("version", rs.getInt("version"));
                        row.put("importanceScore", rs.getDouble("importance_score"));
                        row.put("retrievalCount", rs.getLong("retrieval_count"));
                        row.put("softDeleted", rs.getBoolean("soft_deleted"));
                        row.put("createdAt", timestamp(rs, "created_at"));
                        row.put("updatedAt", timestamp(rs, "updated_at"));
                        return row;
                    },
                    tenantId, userId);

            versions = jdbcTemplate.query(
                    "SELECT mv.memory_id, mv.version, mv.content, mv.change_reason, mv.modified_by, mv.created_at "
                            + "FROM memory_versions mv JOIN memories m ON m.memory_id = mv.memory_id "
                            + "WHERE m.tenant_id = ? AND m.user_id = ? ORDER BY mv.created_at DESC",
                    (rs, rowNum) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("memoryId", rs.getString("memory_id"));
                        row.put("version", rs.getInt("version"));
                        row.put("content", rs.getString("content"));
                        row.put("changeReason", rs.getString("change_reason"));
                        row.put("modifiedBy", rs.getString("modified_by"));
                        row.put("createdAt", timestamp(rs, "created_at"));
                        return row;
                    },
                    tenantId, userId);

            conflicts = jdbcTemplate.query(
                    "SELECT conflict_id, old_memory_id, new_memory_id, similarity_score, "
                            + "resolution_strategy, resolved, created_at FROM memory_conflicts "
                            + "WHERE tenant_id = ? AND (old_memory_id IN (SELECT memory_id FROM memories "
                            + "WHERE tenant_id = ? AND user_id = ?) OR new_memory_id IN (SELECT memory_id "
                            + "FROM memories WHERE tenant_id = ? AND user_id = ?)) ORDER BY created_at DESC",
                    (rs, rowNum) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("conflictId", rs.getString("conflict_id"));
                        row.put("oldMemoryId", rs.getString("old_memory_id"));
                        row.put("newMemoryId", rs.getString("new_memory_id"));
                        row.put("similarityScore", rs.getDouble("similarity_score"));
                        row.put("resolutionStrategy", rs.getString("resolution_strategy"));
                        row.put("resolved", rs.getBoolean("resolved"));
                        row.put("createdAt", timestamp(rs, "created_at"));
                        return row;
                    },
                    tenantId, tenantId, userId, tenantId, userId);

            auditEvents = jdbcTemplate.query(
                    "SELECT audit_id, event_type, resource_type, resource_id, details, timestamp "
                            + "FROM audit_log WHERE tenant_id = ? AND user_id = ? ORDER BY timestamp DESC LIMIT 1000",
                    (rs, rowNum) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("auditId", rs.getString("audit_id"));
                        row.put("eventType", rs.getString("event_type"));
                        row.put("resourceType", rs.getString("resource_type"));
                        row.put("resourceId", rs.getString("resource_id"));
                        row.put("details", rs.getString("details"));
                        row.put("timestamp", timestamp(rs, "timestamp"));
                        return row;
                    },
                    tenantId, userId);
        }

        Map<String, Object> export = new LinkedHashMap<>();
        export.put("userId", userId.toString());
        export.put("tenantId", tenantId.toString());
        export.put("exportedAt", Instant.now().toString());
        export.put("memories", memories);
        export.put("versionHistory", versions);
        export.put("conflicts", conflicts);
        export.put("auditLog", auditEvents);

        log.info("Export complete for userId={}: {} memories, {} versions, {} conflicts",
                userId, memories.size(), versions.size(), conflicts.size());
        return export;
    }

    private static String timestamp(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value != null ? value.toInstant().toString() : null;
    }
}
