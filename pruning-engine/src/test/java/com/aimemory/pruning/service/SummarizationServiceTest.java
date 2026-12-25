package com.aimemory.pruning.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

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
class SummarizationServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private KafkaTemplate<String, Map<String, Object>> kafkaTemplate;

    private SummarizationService summarizationService;

    @BeforeEach
    void setUp() {
        summarizationService = new SummarizationService();
    }

    @Test
    void summarizeMemories_returnsEmptyForEmptyList() {
        // Act
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String result = summarizationService.summarizeMemories(List.of(), tenantId, userId);

        // Assert
        assertEquals("", result);
    }

    @Test
    void summarizeMemories_returnsSingleMemoryContent() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        List<SummarizationService.MemoryContent> memories = List.of(
                new SummarizationService.MemoryContent(UUID.randomUUID(), "Single memory content")
        );

        // Act
        String result = summarizationService.summarizeMemories(memories, tenantId, userId);

        // Assert
        assertEquals("Single memory content", result);
    }

    @Test
    void summarizeMemories_returnsCombinedSummary() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        List<SummarizationService.MemoryContent> memories = List.of(
                new SummarizationService.MemoryContent(UUID.randomUUID(), "First memory about topic A"),
                new SummarizationService.MemoryContent(UUID.randomUUID(), "Second memory about topic B"),
                new SummarizationService.MemoryContent(UUID.randomUUID(), "Third memory about topic C")
        );

        // Act
        String result = summarizationService.summarizeMemories(memories, tenantId, userId);

        // Assert
        assertNotNull(result);
        assertTrue(result.contains("3 memories"));
    }

    @Test
    void summarizeMemories_truncatesLongContent() {
        // Arrange - create content longer than 100 chars
        String longContent = "a".repeat(150);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        List<SummarizationService.MemoryContent> memories = List.of(
                new SummarizationService.MemoryContent(UUID.randomUUID(), longContent),
                new SummarizationService.MemoryContent(UUID.randomUUID(), "another long content " + "b".repeat(150))
        );

        // Act
        String result = summarizationService.summarizeMemories(memories, tenantId, userId);

        // Assert - should be truncated
        assertTrue(result.length() < 350); // Original would be ~310+
    }

    @Test
    void createSemanticMemory_returnsNewUuid() {
        // Arrange
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        String summary = "Test summary";

        // Act
        UUID result = summarizationService.createSemanticMemory(summary, tenantId, userId, conversationId);

        // Assert
        assertNotNull(result);
    }

    @Test
    void createSemanticMemory_persists_row_version_and_publishes_ingested_event() {
        SummarizationService persistent = new SummarizationService(
                jdbcTemplate, kafkaTemplate, "text-embedding-3-small", "v1", 1536);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        when(kafkaTemplate.send(eq("memory.ingested"), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        UUID memoryId = persistent.createSemanticMemory(
                "Summary of 2 memories", tenantId, userId, conversationId);

        assertNotNull(memoryId);
        verify(jdbcTemplate).queryForObject(
                contains("set_config('app.current_tenant_id'"), eq(String.class), eq(tenantId.toString()));
        verify(jdbcTemplate).update(
                contains("INSERT INTO memories"),
                eq(memoryId), eq(tenantId), eq(userId), eq("Summary of 2 memories"),
                eq(conversationId), eq(conversationId), eq("text-embedding-3-small-v1"),
                eq(1536), eq(0.6));
        verify(jdbcTemplate).update(
                contains("INSERT INTO memory_versions"),
                eq(memoryId), eq("Summary of 2 memories"), eq(userId));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("memory.ingested"), eq(memoryId.toString()), eventCaptor.capture());
        Map<String, Object> event = eventCaptor.getValue();
        assertEquals("MEMORY_INGESTED", event.get("eventType"));
        assertEquals(memoryId.toString(), event.get("memoryId"));
        assertEquals(tenantId.toString(), event.get("tenantId"));
        assertEquals(userId.toString(), event.get("userId"));
        assertEquals("SEMANTIC", event.get("memoryType"));
        assertEquals("Summary of 2 memories", event.get("content"));
        assertEquals(conversationId.toString(), event.get("sourceConversationId"));
        assertEquals(conversationId.toString(), event.get("sourceSessionId"));
        assertEquals("text-embedding-3-small-v1", event.get("embeddingModelVersion"));
        assertEquals(1536, event.get("embeddingDimension"));
        assertNotNull(event.get("timestamp"));
    }

    @Test
    void createSemanticMemory_defaults_conversation_provenance_to_memory_id() {
        SummarizationService persistent = new SummarizationService(
                jdbcTemplate, kafkaTemplate, "text-embedding-3-small", "v1", 1536);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        when(kafkaTemplate.send(eq("memory.ingested"), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        UUID memoryId = persistent.createSemanticMemory("Orphan summary", tenantId, userId, null);

        verify(jdbcTemplate).update(
                contains("INSERT INTO memories"),
                eq(memoryId), eq(tenantId), eq(userId), eq("Orphan summary"),
                eq(memoryId), eq(memoryId), eq("text-embedding-3-small-v1"),
                eq(1536), eq(0.6));
    }

    @Test
    void createSemanticMemory_validates_required_arguments() {
        SummarizationService persistent = new SummarizationService(
                jdbcTemplate, kafkaTemplate, "text-embedding-3-small", "v1", 1536);
        assertThrows(IllegalArgumentException.class,
                () -> persistent.createSemanticMemory(" ", UUID.randomUUID(), UUID.randomUUID(), null));
        assertThrows(IllegalArgumentException.class,
                () -> persistent.createSemanticMemory("summary", null, UUID.randomUUID(), null));
        verifyNoInteractions(jdbcTemplate, kafkaTemplate);
    }

    @Test
    void summarizeAndPersist_returns_summary_and_source_count() {
        SummarizationService persistent = new SummarizationService(
                jdbcTemplate, kafkaTemplate, "text-embedding-3-small", "v1", 1536);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        List<SummarizationService.MemoryContent> memories = List.of(
                new SummarizationService.MemoryContent(UUID.randomUUID(), "I live in Seattle."),
                new SummarizationService.MemoryContent(UUID.randomUUID(), "I prefer tea over coffee."));
        when(kafkaTemplate.send(eq("memory.ingested"), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        SummarizationService.SummaryResult result =
                persistent.summarizeAndPersist(memories, tenantId, userId, UUID.randomUUID());

        assertNotNull(result.memoryId());
        assertEquals(2, result.sourceMemoryCount());
        assertTrue(result.summary().contains("Summary of 2 memories"));
        assertTrue(result.summary().contains("I live in Seattle."));
    }

    @Test
    void memoryContent_record() {
        // Arrange & Act
        UUID memoryId = UUID.randomUUID();
        String content = "Test content";
        SummarizationService.MemoryContent memoryContent = new SummarizationService.MemoryContent(memoryId, content);

        // Assert
        assertEquals(memoryId, memoryContent.memoryId());
        assertEquals(content, memoryContent.content());
    }
}