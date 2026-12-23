package com.aimemory.compliance.audit;

import com.aimemory.shared.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes audit.event Kafka messages and persists them to the immutable audit_log table.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class AuditLogConsumer {

    private static final Logger log = LoggerFactory.getLogger(AuditLogConsumer.class);

    private static final UUID NIL_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");

    private final JdbcTemplate jdbcTemplate;

    public AuditLogConsumer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Processes audit events from all services.
     */
    @KafkaListener(topics = "audit.event", groupId = "compliance-audit")
    @Transactional
    public void consumeAuditEvent(Map<String, Object> event) {
        String eventType = asString(event.get("eventType"));
        String tenantIdRaw = asString(event.get("tenantId"));
        String userIdRaw = asString(event.get("userId"));
        String timestampRaw = asString(event.get("timestamp"));

        log.debug("Processing audit event: eventType={}, tenantId={}, userId={}",
                eventType, tenantIdRaw, userIdRaw);

        if (tenantIdRaw == null) {
            log.warn("Skipping audit event without tenantId: eventType={}", eventType);
            return;
        }

        try {
            UUID tenantId = UUID.fromString(tenantIdRaw);
            UUID userId = userIdRaw != null ? UUID.fromString(userIdRaw) : NIL_USER_ID;
            UUID resourceId = parseUuid(asString(event.get("resourceId")));
            String resourceType = asString(event.get("resourceType"));
            if (resourceType == null) {
                resourceType = "MEMORY";
            }
            Instant timestamp = timestampRaw != null ? Instant.parse(timestampRaw) : Instant.now();
            String detailsJson = JsonUtils.toJson(event);

            jdbcTemplate.queryForObject(
                    "SELECT set_config('app.current_tenant_id', ?, true)", String.class, tenantId.toString());
            jdbcTemplate.update(
                    "INSERT INTO audit_log (tenant_id, user_id, event_type, resource_type, "
                            + "resource_id, details, timestamp) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
                    tenantId, userId, eventType != null ? eventType : "UNKNOWN",
                    resourceType, resourceId, detailsJson, Timestamp.from(timestamp));

            log.debug("Audit event persisted: eventType={}", eventType);
        } catch (Exception e) {
            log.error("Failed to persist audit event: {}", e.getMessage(), e);
        }
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String asString(Object value) {
        return value != null ? value.toString() : null;
    }
}
