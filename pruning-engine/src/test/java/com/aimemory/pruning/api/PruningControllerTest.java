package com.aimemory.pruning.api;

import com.aimemory.pruning.service.PruningExecutionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PruningControllerTest {

    @Mock
    private PruningExecutionService executionService;

    private PruningController controller;

    @BeforeEach
    void setUp() {
        controller = new PruningController(executionService);
    }

    @Test
    void status_delegates_to_service() {
        when(executionService.getStatus()).thenReturn(Map.of("activeMemories", 5));
        ResponseEntity<Map<String, Object>> response = controller.status();
        assertEquals(200, response.getStatusCode().value());
        assertEquals(5, response.getBody().get("activeMemories"));
    }

    @Test
    void run_pruning_routes_tenant_and_requires_admin_when_roles_present() {
        UUID tenantId = UUID.randomUUID();
        when(executionService.runPruning(tenantId)).thenReturn(
                new PruningExecutionService.PruneRunResult(1, 3, 2,
                        Instant.now(), Instant.now()));

        ResponseEntity<PruningExecutionService.PruneRunResult> ok =
                controller.runPruning(tenantId.toString(), "ROLE_USER,ROLE_ADMIN");
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(2, ok.getBody().pruned());

        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                () -> controller.runPruning(tenantId.toString(), "ROLE_USER"));
        assertEquals(403, forbidden.getStatusCode().value());

        ResponseStatusException invalidTenant = assertThrows(ResponseStatusException.class,
                () -> controller.runPruning("not-a-uuid", "ROLE_ADMIN"));
        assertEquals(400, invalidTenant.getStatusCode().value());
    }

    @Test
    void run_pruning_without_headers_is_allowed_for_trusted_local_calls() {
        when(executionService.runPruning(null)).thenReturn(
                new PruningExecutionService.PruneRunResult(4, 0, 0,
                        Instant.now(), Instant.now()));
        ResponseEntity<PruningExecutionService.PruneRunResult> ok =
                controller.runPruning(null, null);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(4, ok.getBody().tenantsProcessed());
    }

    @Test
    void hard_delete_requires_admin_when_role_header_is_present() {
        when(executionService.runHardDelete()).thenReturn(
                new PruningExecutionService.HardDeleteResult(2, Instant.now(), Instant.now()));

        assertEquals(200, controller.hardDelete("ROLE_ADMIN").getStatusCode().value());
        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                () -> controller.hardDelete("ROLE_USER"));
        assertEquals(403, forbidden.getStatusCode().value());
    }

    @Test
    void soft_delete_returns_404_when_memory_not_found_and_requires_tenant() {
        UUID memoryId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();
        when(executionService.softDeleteMemory(memoryId, tenantId))
                .thenReturn(new PruningExecutionService.SoftDeleteResult(memoryId, tenantId, false));

        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> controller.softDeleteMemory(memoryId, tenantId.toString(), "ROLE_ADMIN"));
        assertEquals(404, notFound.getStatusCode().value());

        ResponseStatusException missingTenant = assertThrows(ResponseStatusException.class,
                () -> controller.softDeleteMemory(memoryId, null, "ROLE_ADMIN"));
        assertEquals(400, missingTenant.getStatusCode().value());

        when(executionService.softDeleteMemory(memoryId, tenantId))
                .thenReturn(new PruningExecutionService.SoftDeleteResult(memoryId, tenantId, true));
        ResponseEntity<PruningExecutionService.SoftDeleteResult> ok =
                controller.softDeleteMemory(memoryId, tenantId.toString(), "ROLE_ADMIN");
        assertTrue(ok.getBody().deleted());
    }

    @Test
    void summarize_validates_request_identity_and_maps_service_errors() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID memoryId = UUID.randomUUID();

        assertThrows(ResponseStatusException.class,
                () -> controller.summarize(tenantId.toString(), userId.toString(),
                        new PruningController.SummarizeRequest(List.of(), null, null, false)));
        assertThrows(ResponseStatusException.class,
                () -> controller.summarize(null, userId.toString(),
                        new PruningController.SummarizeRequest(List.of(memoryId), null, null, false)));
        assertThrows(ResponseStatusException.class,
                () -> controller.summarize(tenantId.toString(), null,
                        new PruningController.SummarizeRequest(List.of(memoryId), null, null, false)));

        when(executionService.summarizeMemories(eq(List.of(memoryId)), eq(tenantId), eq(userId),
                any(), eq(true))).thenReturn(new PruningExecutionService.SummarizeResult(
                UUID.randomUUID(), "summary", 1, 1, UUID.randomUUID()));
        ResponseEntity<PruningExecutionService.SummarizeResult> ok =
                controller.summarize(tenantId.toString(), userId.toString(),
                        new PruningController.SummarizeRequest(List.of(memoryId), null, null, true));
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(1, ok.getBody().prunedSourceCount());

        when(executionService.summarizeMemories(any(), any(), any(), any(), anyBoolean()))
                .thenThrow(new IllegalArgumentException("No active memories"));
        ResponseStatusException badRequest = assertThrows(ResponseStatusException.class,
                () -> controller.summarize(tenantId.toString(), userId.toString(),
                        new PruningController.SummarizeRequest(List.of(memoryId), null, null, false)));
        assertEquals(400, badRequest.getStatusCode().value());
    }

    @Test
    void summarize_uses_user_id_from_body_when_header_is_absent() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID memoryId = UUID.randomUUID();
        when(executionService.summarizeMemories(eq(List.of(memoryId)), eq(tenantId), eq(userId),
                any(), eq(false))).thenReturn(new PruningExecutionService.SummarizeResult(
                UUID.randomUUID(), "summary", 1, 0, UUID.randomUUID()));

        ResponseEntity<PruningExecutionService.SummarizeResult> ok =
                controller.summarize(tenantId.toString(), null,
                        new PruningController.SummarizeRequest(List.of(memoryId), null, userId, false));
        assertEquals(200, ok.getStatusCode().value());
    }
}
