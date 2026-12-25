package com.aimemory.embedding.reindex;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReindexItemReaderTest {

    private static final UUID NIL = new UUID(0L, 0L);

    @Test
    void reader_pages_through_outdated_rows_and_then_exhausts() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID idA = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID idB = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID idC = UUID.fromString("00000000-0000-0000-0000-000000000003");
        jdbc.rowsByModel.put("model-v2", List.of(
                new ReindexBatchJob.MemoryRecord(idA, tenantId, userId, "one", "model-v1"),
                new ReindexBatchJob.MemoryRecord(idB, tenantId, userId, "two", "model-v1"),
                new ReindexBatchJob.MemoryRecord(idC, tenantId, userId, "three", "model-v1")));

        ReindexBatchJob.ReindexItemReader reader =
                new ReindexBatchJob.ReindexItemReader(jdbc, "model-v2", 2);

        ReindexBatchJob.MemoryRecord first = reader.read();
        ReindexBatchJob.MemoryRecord second = reader.read();
        ReindexBatchJob.MemoryRecord third = reader.read();
        ReindexBatchJob.MemoryRecord end = reader.read();

        assertEquals(idA, first.memoryId());
        assertEquals(idB, second.memoryId());
        assertEquals(idC, third.memoryId());
        assertNull(end);
        assertEquals(2, jdbc.calls.size(), "Reader should fetch one full page and one empty page");
        assertEquals("model-v2", jdbc.calls.get(0)[0]);
        assertEquals(NIL, jdbc.calls.get(0)[1]);
        assertEquals(2, jdbc.calls.get(0)[2]);
        assertEquals(idB, jdbc.calls.get(1)[1]);
    }

    @Test
    void before_step_resets_reader_state_and_picks_up_active_model_version() {
        FakeJdbcTemplate jdbc = new FakeJdbcTemplate();
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID oldId = UUID.randomUUID();
        UUID newId = UUID.randomUUID();
        jdbc.rowsByModel.put("model-v2", List.of(
                new ReindexBatchJob.MemoryRecord(oldId, tenantId, userId, "old row", "model-v1")));
        jdbc.rowsByModel.put("model-v3", List.of(
                new ReindexBatchJob.MemoryRecord(newId, tenantId, userId, "new row", "model-v2")));

        AtomicReference<String> active = new AtomicReference<>("model-v2");
        ReindexBatchJob.ReindexItemReader reader =
                new ReindexBatchJob.ReindexItemReader(jdbc, active::get, 10);

        ReindexBatchJob.MemoryRecord firstRun = reader.read();
        assertEquals(oldId, firstRun.memoryId());
        assertNull(reader.read());
        assertTrue(jdbc.calls.get(0)[0].equals("model-v2"));

        // Simulate a model switch + next job execution on the same singleton reader bean.
        active.set("model-v3");
        reader.beforeStep(null);
        ReindexBatchJob.MemoryRecord secondRun = reader.read();
        assertEquals(newId, secondRun.memoryId());
        assertNull(reader.read());
        assertEquals("model-v3", jdbc.calls.get(jdbc.calls.size() - 1)[0]);
    }

    private static class FakeJdbcTemplate extends JdbcTemplate {
        final Map<String, List<ReindexBatchJob.MemoryRecord>> rowsByModel = new HashMap<>();
        final List<Object[]> calls = new ArrayList<>();

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            calls.add(args);
            String activeModel = (String) args[0];
            UUID lastId = (UUID) args[1];
            int pageSize = (Integer) args[2];
            List<ReindexBatchJob.MemoryRecord> source = rowsByModel.getOrDefault(activeModel, List.of());
            int start = 0;
            if (!NIL.equals(lastId)) {
                start = source.size();
                for (int i = 0; i < source.size(); i++) {
                    if (source.get(i).memoryId().equals(lastId)) {
                        start = i + 1;
                        break;
                    }
                }
            }
            List<T> result = new ArrayList<>();
            try {
                for (int i = start; i < source.size(); i++) {
                    ReindexBatchJob.MemoryRecord record = source.get(i);
                    if (result.size() >= pageSize) {
                        break;
                    }
                    ResultSet rs = mock(ResultSet.class);
                    lenient().when(rs.getString("memory_id")).thenReturn(record.memoryId().toString());
                    lenient().when(rs.getString("tenant_id")).thenReturn(record.tenantId().toString());
                    lenient().when(rs.getString("user_id")).thenReturn(record.userId().toString());
                    lenient().when(rs.getString("content")).thenReturn(record.content());
                    lenient().when(rs.getString("embedding_model_version"))
                            .thenReturn(record.embeddingModelVersion());
                    result.add(rowMapper.mapRow(rs, result.size()));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return result;
        }
    }
}
