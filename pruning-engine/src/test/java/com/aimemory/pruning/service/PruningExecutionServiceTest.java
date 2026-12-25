package com.aimemory.pruning.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PruningExecutionServiceTest {

    @Mock
    private PruningDecisionService decisionService;
    @Mock
    private SoftDeleteService softDeleteService;
    @Mock
    private SummarizationService summarizationService;
    @Mock
    private KafkaTemplate<String, Map<String, Object>> kafkaTemplate;

    private FakeJdbcTemplate jdbcTemplate;
    private PruningExecutionService service;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new FakeJdbcTemplate();
        service = new PruningExecutionService(
                decisionService, softDeleteService, summarizationService, kafkaTemplate, jdbcTemplate);
        lenient().when(kafkaTemplate.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void runPruning_for_single_tenant_soft_deletes_and_publishes_events() {
        UUID tenantId = UUID.randomUUID();
        UUID memoryA = UUID.randomUUID();
        UUID memoryB = UUID.randomUUID();
        when(decisionService.findPruningCandidates(tenantId)).thenReturn(List.of(memoryA, memoryB));
        when(softDeleteService.softDeleteBatch(List.of(memoryA, memoryB), tenantId)).thenReturn(2);

        PruningExecutionService.PruneRunResult result = service.runPruning(tenantId);

        assertEquals(1, result.tenantsProcessed());
        assertEquals(2, result.candidates());
        assertEquals(2, result.pruned());
        assertNotNull(result.startedAt());
        assertNotNull(result.completedAt());
        verify(decisionService, never()).findAllTenantIds();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate, times(2)).send(eq("memory.pruned"), anyString(), captor.capture());
        List<Map<String, Object>> events = captor.getAllValues();
        assertEquals("MEMORY_PRUNED", events.get(0).get("eventType"));
        assertEquals(tenantId.toString(), events.get(0).get("tenantId"));
        assertTrue(events.stream().map(e -> e.get("memoryId").toString()).toList()
                .containsAll(List.of(memoryA.toString(), memoryB.toString())));
    }

    @Test
    void runPruning_all_tenants_skips_tenants_without_candidates() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID memoryB = UUID.randomUUID();
        when(decisionService.findAllTenantIds()).thenReturn(List.of(tenantA, tenantB));
        when(decisionService.findPruningCandidates(tenantA)).thenReturn(List.of());
        when(decisionService.findPruningCandidates(tenantB)).thenReturn(List.of(memoryB));
        when(softDeleteService.softDeleteBatch(List.of(memoryB), tenantB)).thenReturn(1);

        PruningExecutionService.PruneRunResult result = service.runPruning(null);

        assertEquals(2, result.tenantsProcessed());
        assertEquals(1, result.candidates());
        assertEquals(1, result.pruned());
        verify(softDeleteService, never()).softDeleteBatch(List.of(), tenantA);
        verify(kafkaTemplate, times(1)).send(eq("memory.pruned"), eq(memoryB.toString()), any());
    }

    @Test
    void runHardDelete_delegates_to_soft_delete_service() {
        when(softDeleteService.hardDeleteEligible()).thenReturn(7);

        PruningExecutionService.HardDeleteResult result = service.runHardDelete();

        assertEquals(7, result.deleted());
        assertNotNull(result.startedAt());
        assertNotNull(result.completedAt());
    }

    @Test
    void softDeleteMemory_publishes_event_only_when_deleted() {
        UUID tenantId = UUID.randomUUID();
        UUID memoryId = UUID.randomUUID();
        when(softDeleteService.softDelete(memoryId, tenantId)).thenReturn(true, false);

        PruningExecutionService.SoftDeleteResult first = service.softDeleteMemory(memoryId, tenantId);
        assertTrue(first.deleted());
        verify(kafkaTemplate, times(1)).send(eq("memory.pruned"), eq(memoryId.toString()), any());

        PruningExecutionService.SoftDeleteResult second = service.softDeleteMemory(memoryId, tenantId);
        assertFalse(second.deleted());
        verify(kafkaTemplate, times(1)).send(anyString(), anyString(), any());
    }

    @Test
    void summarizeMemories_loads_sources_persists_summary_and_optionally_prunes_sources() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID memoryA = UUID.randomUUID();
        UUID memoryB = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        UUID summaryId = UUID.randomUUID();
        jdbcTemplate.memoryRows = List.of(
                new Object[]{memoryA, "I live in Seattle."},
                new Object[]{memoryB, "I prefer tea over coffee."});
        jdbcTemplate.conversationRows = List.of(conversationId);

        when(summarizationService.summarizeAndPersist(any(), eq(tenantId), eq(userId), eq(conversationId)))
                .thenReturn(new SummarizationService.SummaryResult(summaryId, "summary", 2));
        when(softDeleteService.softDeleteBatch(List.of(memoryA, memoryB), tenantId)).thenReturn(2);

        PruningExecutionService.SummarizeResult result =
                service.summarizeMemories(List.of(memoryA, memoryB), tenantId, userId, null, true);

        assertEquals(summaryId, result.memoryId());
        assertEquals("summary", result.summary());
        assertEquals(2, result.sourceMemoryCount());
        assertEquals(2, result.prunedSourceCount());
        assertEquals(conversationId, result.sourceConversationId());
        verify(summarizationService).summarizeAndPersist(
                eq(List.of(
                        new SummarizationService.MemoryContent(memoryA, "I live in Seattle."),
                        new SummarizationService.MemoryContent(memoryB, "I prefer tea over coffee."))),
                eq(tenantId), eq(userId), eq(conversationId));
        verify(softDeleteService).softDeleteBatch(List.of(memoryA, memoryB), tenantId);
        verify(kafkaTemplate, times(2)).send(eq("memory.pruned"), anyString(), any());
    }

    @Test
    void summarizeMemories_rejects_missing_or_empty_inputs() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> service.summarizeMemories(List.of(), tenantId, userId, null, false));
        assertThrows(IllegalArgumentException.class,
                () -> service.summarizeMemories(List.of(UUID.randomUUID()), tenantId, null, null, false));

        assertThrows(IllegalArgumentException.class,
                () -> service.summarizeMemories(List.of(UUID.randomUUID()), tenantId, userId, null, false));
    }

    @Test
    void getStatus_reports_thresholds_and_safe_counts() {
        when(decisionService.getImportanceThreshold()).thenReturn(0.15);
        when(decisionService.getInactivityDays()).thenReturn(90);
        when(softDeleteService.getHoldDays()).thenReturn(30);
        jdbcTemplate.count = 4L;

        Map<String, Object> status = service.getStatus();

        assertEquals(0.15, status.get("importanceThreshold"));
        assertEquals(90, status.get("inactivityDays"));
        assertEquals(30, status.get("holdDays"));
        assertEquals(4L, status.get("activeMemories"));
        assertNotNull(status.get("timestamp"));
    }

    /**
     * Minimal JdbcTemplate test double handling the exact query overloads used by the service.
     */
    private static class FakeJdbcTemplate extends JdbcTemplate {
        List<Object[]> memoryRows = new ArrayList<>();
        List<UUID> conversationRows = new ArrayList<>();
        long count = 0L;

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("source_conversation_id")) {
                return mapRows(conversationRows, rowMapper);
            }
            return mapRows(memoryRows, rowMapper);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType) {
            if (Long.class.equals(requiredType)) {
                return (T) Long.valueOf(count);
            }
            return requiredType.cast("ok");
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            return requiredType.cast("ok");
        }

        @SuppressWarnings("unchecked")
        private <T> List<T> mapRows(List<?> rows, RowMapper<T> rowMapper) {
            List<T> result = new ArrayList<>();
            try {
                for (Object row : rows) {
                    ResultSet rs = mock(ResultSet.class);
                    if (row instanceof Object[]) {
                        Object[] values = (Object[]) row;
                        lenient().when(rs.getString("memory_id")).thenReturn(values[0].toString());
                        lenient().when(rs.getString("content")).thenReturn(values[1].toString());
                    } else {
                        lenient().when(rs.getString("source_conversation_id"))
                                .thenReturn(row.toString());
                    }
                    result.add(rowMapper.mapRow(rs, result.size()));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return result;
        }
    }
}
