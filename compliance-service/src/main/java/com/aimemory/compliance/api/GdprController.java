package com.aimemory.compliance.api;

import com.aimemory.compliance.service.DataExportService;
import com.aimemory.compliance.service.ErasureOrchestrationService;
import com.aimemory.shared.domain.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * REST controller for GDPR compliance operations.
 *
 * @author agent
 * @since 1.0.0
 */
@RestController
@RequestMapping("/api/v1/gdpr")
public class GdprController {

    private static final Logger log = LoggerFactory.getLogger(GdprController.class);

    private final ErasureOrchestrationService erasureService;
    private final DataExportService exportService;

    public GdprController(
            ErasureOrchestrationService erasureService,
            DataExportService exportService) {
        this.erasureService = erasureService;
        this.exportService = exportService;
    }

    /**
     * Initiates GDPR erasure request for a user.
     */
    @PostMapping("/erasure")
    public ResponseEntity<Map<String, Object>> initiateErasure(
            @RequestBody ErasureRequest request) {

        UUID tenantId = TenantContext.getTenantId();
        UUID userId = request.userId();
        if (tenantId == null) {
            throw new IllegalArgumentException("Missing tenant identity");
        }
        if (userId == null) {
            throw new IllegalArgumentException("userId is required");
        }
        UUID requestId = UUID.randomUUID();

        log.info("Erasure request: requestId={}, tenantId={}, userId={}", requestId, tenantId, userId);

        erasureService.initiateErasure(tenantId, userId, requestId);

        return ResponseEntity.accepted().body(Map.of(
                "requestId", requestId.toString(),
                "status", "PROCESSING",
                "message", "Erasure request accepted. Will complete within 72 hours."
        ));
    }

    /**
     * Checks erasure request status.
     */
    @GetMapping("/erasure/{requestId}")
    public ResponseEntity<Map<String, Object>> getErasureStatus(
            @PathVariable UUID requestId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String tenantIdHeader) {

        UUID tenantId = TenantContext.getTenantId();
        if (tenantId == null && tenantIdHeader != null && !tenantIdHeader.isBlank()) {
            tenantId = UUID.fromString(tenantIdHeader);
        }
        if (tenantId == null) {
            throw new IllegalArgumentException("Missing tenant identity");
        }

        return erasureService.getRequestStatus(tenantId, requestId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of(
                        "requestId", requestId.toString(),
                        "status", "NOT_FOUND")));
    }

    /**
     * Exports all data for a user (GDPR right to export).
     */
    @GetMapping("/export/{userId}")
    public ResponseEntity<String> exportUserData(
            @PathVariable UUID userId,
            @RequestHeader("X-Tenant-Id") String tenantIdHeader) {

        UUID tenantId = TenantContext.getTenantId();
        if (tenantId == null && tenantIdHeader != null && !tenantIdHeader.isBlank()) {
            tenantId = UUID.fromString(tenantIdHeader);
        }
        if (tenantId == null) {
            throw new IllegalArgumentException("Missing tenant identity");
        }

        log.info("Export request: tenantId={}, userId={}", tenantId, userId);

        Map<String, Object> data = exportService.exportUserData(tenantId, userId);

        String json;
        try {
            json = com.aimemory.shared.util.JsonUtils.toJson(data);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize export data", e);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentDispositionFormData("attachment", "export-" + userId + ".json");

        return ResponseEntity.ok()
                .headers(headers)
                .body(json);
    }

    public record ErasureRequest(UUID userId) {}
}