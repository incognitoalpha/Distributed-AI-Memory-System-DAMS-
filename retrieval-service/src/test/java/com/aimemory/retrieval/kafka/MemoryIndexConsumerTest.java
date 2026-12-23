package com.aimemory.retrieval.kafka;

import com.aimemory.retrieval.index.MemoryIndexService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class MemoryIndexConsumerTest {

    @Test
    void vectorDeletionEventOnlyDeletesVectors() {
        MemoryIndexService indexService = mock(MemoryIndexService.class);
        MemoryIndexConsumer consumer = new MemoryIndexConsumer(indexService);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        consumer.handleVectorDeletion(Map.of(
                "tenantId", tenantId.toString(),
                "userId", userId.toString()));

        verify(indexService).deleteUserVectors(tenantId, userId);
        verify(indexService, never()).deleteUserSearchDocuments(tenantId, userId);
    }

    @Test
    void searchDeletionEventOnlyDeletesSearchDocuments() {
        MemoryIndexService indexService = mock(MemoryIndexService.class);
        MemoryIndexConsumer consumer = new MemoryIndexConsumer(indexService);
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        consumer.handleSearchDeletion(Map.of(
                "tenantId", tenantId.toString(),
                "userId", userId.toString()));

        verify(indexService).deleteUserSearchDocuments(tenantId, userId);
        verify(indexService, never()).deleteUserVectors(tenantId, userId);
    }
}
