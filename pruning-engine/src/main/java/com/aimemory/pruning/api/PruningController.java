package com.aimemory.pruning.api;

import com.aimemory.pruning.service.PruningExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REST API for manual pruning lifecycle execution: soft-delete runs, hard-delete
 * maintenance, single-memory soft delete, and cluster summarization with real
 * semantic-memory persistence.
 *
 * <p>Identity headers ({@code X-Tenant-Id}, {@code X-User-Id}, {@code X-User-Roles}) are
 * injected by the gateway from the validated JWT. When the roles header is present the
 * administrative operations require {@code ROLE_ADMIN}.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@RestController
@RequestMapping("/api/v1/pruning")
public class PruningController {

    private static final Logger log = LoggerFactory.getLogger(PruningController.class);
    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    private final PruningExecutionService executionService;

    public PruningController(PruningExecutionService executionService) {
        this.executionService = executionService;
    }

    /**
     * Returns pruning thresholds and current queue/memory counters.
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(executionService.getStatus());
    }

    /**
     * Runs the pruning decision + soft-delete flow. When invoked through the gateway
     * (tenant header present) only the caller's tenant is processed.
     */
    @PostMapping("/run")
    public ResponseEntity<PruningExecutionService.PruneRunResult> runPruning(
            @RequestHeader(value = "X-Tenant-Id", required = false) String tenantHeader,
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader) {
        requireAdminIfRolesPresent(rolesHeader);
        UUID tenantId = parseOptionalUuid(tenantHeader, "X-Tenant-Id");
        log.info("Manual pruning run requested tenantId={}", tenantId);
        return ResponseEntity.ok(executionService.runPruning(tenantId));
    }

    /**
     * Permanently deletes soft-deleted memories whose hard-delete hold has elapsed.
     */
    @PostMapping("/hard-delete")
    public ResponseEntity<PruningExecutionService.HardDeleteResult> hardDelete(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader) {
        requireAdminIfRolesPresent(rolesHeader);
        log.info("Manual hard-delete run requested");
        return ResponseEntity.ok(executionService.runHardDelete());
    }

    /**
     * Soft-deletes a single memory within the caller's tenant.
     */
    @PostMapping("/memories/{memoryId}/soft-delete")
    public ResponseEntity<PruningExecutionService.SoftDeleteResult> softDeleteMemory(
            @PathVariable UUID memoryId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String tenantHeader,
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader) {
        requireAdminIfRolesPresent(rolesHeader);
        UUID tenantId = requireUuid(tenantHeader, "X-Tenant-Id");
        PruningExecutionService.SoftDeleteResult result =
                executionService.softDeleteMemory(memoryId, tenantId);
        if (!result.deleted()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Active memory not found in this tenant: " + memoryId);
        }
        return ResponseEntity.ok(result);
    }

    /**
     * Summarizes the supplied memories into a persisted semantic memory, optionally
     * soft-deleting the source memories afterwards.
     */
    @PostMapping("/summarize")
    public ResponseEntity<PruningExecutionService.SummarizeResult> summarize(
            @RequestHeader(value = "X-Tenant-Id", required = false) String tenantHeader,
            @RequestHeader(value = "X-User-Id", required = false) String userHeader,
            @RequestBody SummarizeRequest request) {
        if (request == null || request.memoryIds() == null || request.memoryIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "memoryIds is required");
        }
        UUID tenantId = requireUuid(tenantHeader, "X-Tenant-Id");
        UUID userId = parseOptionalUuid(userHeader, "X-User-Id");
        if (userId == null) {
            userId = request.userId();
        }
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "X-User-Id header or userId in body is required");
        }
        try {
            PruningExecutionService.SummarizeResult result = executionService.summarizeMemories(
                    request.memoryIds(),
                    tenantId,
                    userId,
                    request.sourceConversationId(),
                    Boolean.TRUE.equals(request.pruneSources()));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private static UUID requireUuid(String value, String headerName) {
        UUID parsed = parseOptionalUuid(value, headerName);
        if (parsed == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, headerName + " header is required");
        }
        return parsed;
    }

    private static UUID parseOptionalUuid(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid " + name + " UUID");
        }
    }

    private static void requireAdminIfRolesPresent(String rolesHeader) {
        if (rolesHeader == null || rolesHeader.isBlank()) {
            // Direct service-to-service call without gateway identity headers (trusted local network).
            return;
        }
        for (String role : rolesHeader.split(",")) {
            if (ROLE_ADMIN.equals(role.trim())) {
                return;
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ROLE_ADMIN is required");
    }

    public record SummarizeRequest(
            List<UUID> memoryIds,
            UUID sourceConversationId,
            UUID userId,
            Boolean pruneSources
    ) {}
}
