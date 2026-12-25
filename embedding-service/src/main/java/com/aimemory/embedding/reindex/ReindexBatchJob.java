package com.aimemory.embedding.reindex;

import com.aimemory.embedding.service.EmbeddingGenerationService;
import com.aimemory.embedding.service.ModelVersionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobExecutionListener;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.ItemReader;
import org.springframework.batch.item.ItemWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Spring Batch job for reindexing memories when the embedding model changes.
 * Reads non-deleted memories whose {@code embedding_model_version} differs from the active
 * model, regenerates embeddings, updates Weaviate, and marks the rows with the new model
 * version and dimension.
 *
 * @author agent
 * @since 1.0.0
 */
@Configuration
public class ReindexBatchJob {

    private static final Logger log = LoggerFactory.getLogger(ReindexBatchJob.class);

    private static final UUID NIL_UUID = new UUID(0L, 0L);

    @Value("${reindex.chunk-size:500}")
    private int chunkSize;

    private final EmbeddingGenerationService embeddingService;
    private final ReindexClient reindexClient;
    private final JdbcTemplate jdbcTemplate;
    private final ModelVersionRegistry modelRegistry;

    public ReindexBatchJob(
            EmbeddingGenerationService embeddingService,
            ReindexClient reindexClient,
            JdbcTemplate jdbcTemplate,
            ModelVersionRegistry modelRegistry) {
        this.embeddingService = embeddingService;
        this.reindexClient = reindexClient;
        this.jdbcTemplate = jdbcTemplate;
        this.modelRegistry = modelRegistry;
    }

    @Bean
    public Job reindexJob(JobRepository jobRepository, Step reindexStep) {
        return new JobBuilder("reindexJob", jobRepository)
                .listener(jobExecutionListener())
                .start(reindexStep)
                .build();
    }

    @Bean
    public Step reindexStep(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            ItemReader<MemoryRecord> reader,
            ItemProcessor<MemoryRecord, ReindexResult> processor,
            ItemWriter<ReindexResult> writer) {

        return new StepBuilder("reindexStep", jobRepository)
                .<MemoryRecord, ReindexResult>chunk(Math.max(1, chunkSize), transactionManager)
                .reader(reader)
                .processor(processor)
                .writer(writer)
                .build();
    }

    @Bean
    public ItemReader<MemoryRecord> reindexReader() {
        // Resolve the active model version and reset reader state at the start of every
        // step execution so repeated runs and model switches reindex correctly.
        return new ReindexItemReader(
                jdbcTemplate,
                () -> modelRegistry.getActiveModel().getFullVersion(),
                Math.max(1, chunkSize));
    }

    @Bean
    public ItemProcessor<MemoryRecord, ReindexResult> reindexProcessor() {
        return memory -> {
            try {
                EmbeddingGenerationService.EmbeddingResult embedding =
                        embeddingService.generateEmbedding(memory.content());
                if (!embedding.success() || embedding.vector() == null || embedding.vector().isEmpty()) {
                    return new ReindexResult(
                            memory.memoryId(),
                            memory.tenantId(),
                            embedding.dimension(),
                            false,
                            "Embedding generation returned no vector");
                }
                reindexClient.updateVector(memory.memoryId(), memory.tenantId(), embedding.vector());
                return new ReindexResult(
                        memory.memoryId(),
                        memory.tenantId(),
                        embedding.vector().size(),
                        true,
                        null);
            } catch (Exception e) {
                log.error("Failed to reindex memoryId={}", memory.memoryId(), e);
                return new ReindexResult(
                        memory.memoryId(),
                        memory.tenantId(),
                        0,
                        false,
                        e.getMessage());
            }
        };
    }

    @Bean
    public ItemWriter<ReindexResult> reindexWriter() {
        return results -> {
            int successCount = 0;
            int failureCount = 0;
            ModelVersionRegistry.ModelInfo activeModel = modelRegistry.getActiveModel();
            String fullVersion = activeModel.getFullVersion();

            for (ReindexResult result : results) {
                if (!result.success()) {
                    failureCount++;
                    log.warn("Reindex failed for memoryId={}: {}",
                            result.memoryId(), result.error());
                    continue;
                }
                try {
                    // Keep tenant RLS context correct in case the DB role is constrained.
                    jdbcTemplate.queryForObject(
                            "SELECT set_config('app.current_tenant_id', ?, true)",
                            String.class, result.tenantId().toString());
                } catch (Exception e) {
                    log.debug("Unable to set RLS tenant context during reindex: {}", e.getMessage());
                }
                int updated = jdbcTemplate.update(
                        "UPDATE memories SET embedding_model_version = ?, embedding_dimension = ?, "
                                + "updated_at = NOW() WHERE memory_id = ? AND tenant_id = ?",
                        fullVersion,
                        result.dimension() > 0 ? result.dimension() : activeModel.dimension(),
                        result.memoryId(),
                        result.tenantId());
                if (updated > 0) {
                    successCount++;
                } else {
                    failureCount++;
                    log.warn("Reindexed memory row not found for update: memoryId={}", result.memoryId());
                }
            }

            log.info("Reindex chunk completed: success={}, failures={}", successCount, failureCount);
        };
    }

    @Bean
    public JobExecutionListener jobExecutionListener() {
        return new JobExecutionListener() {
            @Override
            public void beforeJob(JobExecution jobExecution) {
                log.info("Starting reindex job: {}", jobExecution.getJobParameters());
            }

            @Override
            public void afterJob(JobExecution jobExecution) {
                log.info("Reindex job completed with status: {}", jobExecution.getStatus());
            }
        };
    }

    // Supporting classes

    public record MemoryRecord(
            UUID memoryId,
            UUID tenantId,
            UUID userId,
            String content,
            String embeddingModelVersion
    ) {
    }

    public record ReindexResult(
            UUID memoryId,
            UUID tenantId,
            int dimension,
            boolean success,
            String error
    ) {
    }

    /**
     * Keyset-paginated reader over outdated memory rows. Buffers one page at a time and
     * emits individual records so Spring Batch chunk processing/commit works normally.
     */
    public static class ReindexItemReader implements ItemReader<MemoryRecord>, StepExecutionListener {
        private final JdbcTemplate jdbcTemplate;
        private final java.util.function.Supplier<String> activeModelVersionSupplier;
        private final String fixedActiveModelVersion;
        private final int pageSize;
        private final Deque<MemoryRecord> buffer = new ArrayDeque<>();
        private String activeModelVersion;
        private UUID lastMemoryId = NIL_UUID;
        private boolean exhausted = false;

        public ReindexItemReader(JdbcTemplate jdbcTemplate, String activeModelVersion, int pageSize) {
            this.jdbcTemplate = jdbcTemplate;
            this.fixedActiveModelVersion = activeModelVersion;
            this.activeModelVersionSupplier = null;
            this.activeModelVersion = activeModelVersion;
            this.pageSize = Math.max(1, pageSize);
        }

        public ReindexItemReader(
                JdbcTemplate jdbcTemplate,
                java.util.function.Supplier<String> activeModelVersionSupplier,
                int pageSize) {
            this.jdbcTemplate = jdbcTemplate;
            this.fixedActiveModelVersion = null;
            this.activeModelVersionSupplier = activeModelVersionSupplier;
            this.activeModelVersion = activeModelVersionSupplier.get();
            this.pageSize = Math.max(1, pageSize);
        }

        /**
         * Resets pagination state and picks up the currently active model version for each
         * step execution (important because the reader bean is a singleton).
         */
        @Override
        public void beforeStep(StepExecution stepExecution) {
            this.buffer.clear();
            this.lastMemoryId = NIL_UUID;
            this.exhausted = false;
            if (activeModelVersionSupplier != null) {
                this.activeModelVersion = activeModelVersionSupplier.get();
            } else {
                this.activeModelVersion = fixedActiveModelVersion;
            }
        }

        @Override
        public MemoryRecord read() {
            if (buffer.isEmpty() && !exhausted) {
                fetchNextPage();
            }
            return buffer.pollFirst();
        }

        private void fetchNextPage() {
            try {
                List<MemoryRecord> rows = jdbcTemplate.query(
                        "SELECT memory_id, tenant_id, user_id, content, embedding_model_version "
                                + "FROM memories WHERE soft_deleted = false "
                                + "AND embedding_model_version <> ? AND memory_id > ? "
                                + "ORDER BY memory_id LIMIT ?",
                        (rs, rowNum) -> new MemoryRecord(
                                UUID.fromString(rs.getString("memory_id")),
                                UUID.fromString(rs.getString("tenant_id")),
                                UUID.fromString(rs.getString("user_id")),
                                rs.getString("content"),
                                rs.getString("embedding_model_version")),
                        activeModelVersion,
                        lastMemoryId,
                        pageSize);
                if (rows.isEmpty()) {
                    exhausted = true;
                    return;
                }
                for (MemoryRecord row : rows) {
                    buffer.addLast(row);
                }
                lastMemoryId = rows.get(rows.size() - 1).memoryId();
                if (rows.size() < pageSize) {
                    // No more rows after this page; avoid an extra empty query.
                    exhausted = true;
                }
            } catch (Exception e) {
                log.error("Failed to read memories for reindex: {}", e.getMessage(), e);
                exhausted = true;
                throw new IllegalStateException("Failed to read memories for reindex", e);
            }
        }
    }

    public interface ReindexClient {
        void updateVector(UUID memoryId, UUID tenantId, List<Double> vector);
    }
}
