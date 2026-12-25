package com.aimemory.pruning.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Summarizes clusters of episodic memories into semantic memories and persists the
 * resulting semantic memory so it flows through the normal embedding/retrieval pipeline.
 *
 * <p>Persistence writes the canonical {@code memories} row (memory_type = SEMANTIC) and
 * its initial {@code memory_versions} row, then publishes a {@code memory.ingested}
 * event to Kafka. The embedding-service embeds the summary and the retrieval-service
 * indexes it into Weaviate/OpenSearch, making the summary retrievable like any other
 * memory.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class SummarizationService {

    private static final Logger log = LoggerFactory.getLogger(SummarizationService.class);

    private static final String DEFAULT_MODEL_NAME = "text-embedding-3-small";
    private static final String DEFAULT_MODEL_VERSION = "v1";
    private static final int DEFAULT_DIMENSION = 1536;
    private static final double DEFAULT_IMPORTANCE = 0.6;

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, Map<String, Object>> kafkaTemplate;
    private final String embeddingModelVersion;
    private final int embeddingDimension;

    /**
     * Unit-test constructor without database or Kafka access.
     */
    public SummarizationService() {
        this(null, null, DEFAULT_MODEL_NAME, DEFAULT_MODEL_VERSION, DEFAULT_DIMENSION);
    }

    @Autowired
    public SummarizationService(
            JdbcTemplate jdbcTemplate,
            KafkaTemplate<String, Map<String, Object>> kafkaTemplate,
            @Value("${embedding.model.name:text-embedding-3-small}") String modelName,
            @Value("${embedding.model.version:v1}") String modelVersion,
            @Value("${embedding.model.dimension:1536}") int dimension) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        String name = (modelName == null || modelName.isBlank()) ? DEFAULT_MODEL_NAME : modelName.trim();
        String version = (modelVersion == null || modelVersion.isBlank()) ? DEFAULT_MODEL_VERSION : modelVersion.trim();
        this.embeddingModelVersion = name + "-" + version;
        this.embeddingDimension = dimension > 0 ? dimension : DEFAULT_DIMENSION;
    }

    /**
     * Summarizes a cluster of episodic memories into a single semantic memory.
     * The semantic memory captures the essential information from the cluster.
     *
     * @param memories list of episodic memories to summarize
     * @param tenantId the tenant ID
     * @param userId the user ID
     * @return the new semantic memory content
     */
    public String summarizeMemories(List<MemoryContent> memories, UUID tenantId, UUID userId) {
        if (memories == null || memories.isEmpty()) {
            return "";
        }

        if (memories.size() == 1) {
            return memories.get(0).content();
        }

        log.info("Summarizing {} memories for tenantId={}, userId={}",
                memories.size(), tenantId, userId);

        String summary = generateSimpleSummary(memories);

        log.info("Summary generated (length={})", summary.length());
        return summary;
    }

    /**
     * Summarizes the cluster and persists the result as a semantic memory.
     */
    @Transactional
    public SummaryResult summarizeAndPersist(
            List<MemoryContent> memories,
            UUID tenantId,
            UUID userId,
            UUID sourceConversationId) {
        String summary = summarizeMemories(memories, tenantId, userId);
        if (summary == null || summary.isBlank()) {
            throw new IllegalArgumentException("No memory content available to summarize");
        }
        UUID memoryId = createSemanticMemory(summary, tenantId, userId, sourceConversationId);
        return new SummaryResult(memoryId, summary, memories != null ? memories.size() : 0);
    }

    /**
     * Simple summary generation for development. Keeps the first 100 characters of up to
     * three memories with a count prefix; deterministic and dependency-free.
     */
    private String generateSimpleSummary(List<MemoryContent> memories) {
        StringBuilder sb = new StringBuilder();
        sb.append("Summary of ").append(memories.size()).append(" memories: ");

        for (int i = 0; i < Math.min(3, memories.size()); i++) {
            String content = memories.get(i).content();
            if (content == null) {
                content = "";
            }
            content = content.trim().replaceAll("\\s+", " ");
            if (content.length() > 100) {
                content = content.substring(0, 100) + "...";
            }
            sb.append(content).append(" ");
        }

        return sb.toString().trim();
    }

    /**
     * Creates a new semantic memory from summarized content. When database access is
     * configured the memory row and initial version are persisted and a
     * {@code memory.ingested} event is published so the summary is embedded and indexed.
     *
     * @param summary the summarized content
     * @param tenantId the tenant ID
     * @param userId the user ID
     * @param sourceConversationId source conversation for provenance (defaults to a new ID)
     * @return the new memory ID
     */
    @Transactional
    public UUID createSemanticMemory(String summary, UUID tenantId, UUID userId, UUID sourceConversationId) {
        if (summary == null || summary.isBlank()) {
            throw new IllegalArgumentException("Summary must not be null or blank");
        }
        if (tenantId == null || userId == null) {
            throw new IllegalArgumentException("tenantId and userId are required");
        }

        UUID newMemoryId = UUID.randomUUID();
        UUID conversationId = sourceConversationId != null ? sourceConversationId : newMemoryId;

        if (jdbcTemplate == null || kafkaTemplate == null) {
            // Isolated unit-test mode: no persistence configured.
            log.info("Semantic memory created without persistence (test mode): memoryId={}", newMemoryId);
            return newMemoryId;
        }

        log.info("Creating semantic memory for tenantId={}, userId={}", tenantId, userId);
        setTenantContext(tenantId);

        jdbcTemplate.update(
                "INSERT INTO memories (memory_id, tenant_id, user_id, content, memory_type, "
                        + "source_conversation_id, source_session_id, version, embedding_model_version, "
                        + "embedding_dimension, importance_score, retrieval_count, soft_deleted, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'SEMANTIC', ?, ?, 1, ?, ?, ?, 0, false, NOW(), NOW())",
                newMemoryId,
                tenantId,
                userId,
                summary,
                conversationId,
                conversationId,
                embeddingModelVersion,
                embeddingDimension,
                DEFAULT_IMPORTANCE);

        jdbcTemplate.update(
                "INSERT INTO memory_versions (memory_id, version, content, change_reason, modified_by) "
                        + "VALUES (?, 1, ?, 'Semantic summary created', ?)",
                newMemoryId, summary, userId);

        publishMemoryIngested(newMemoryId, tenantId, userId, conversationId, summary);

        log.info("Semantic memory persisted: memoryId={} tenantId={} userId={}",
                newMemoryId, tenantId, userId);
        return newMemoryId;
    }

    private void setTenantContext(UUID tenantId) {
        jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant_id', ?, true)",
                String.class,
                tenantId.toString());
    }

    private void publishMemoryIngested(
            UUID memoryId,
            UUID tenantId,
            UUID userId,
            UUID conversationId,
            String summary) {
        Map<String, Object> event = new HashMap<>();
        event.put("eventType", "MEMORY_INGESTED");
        event.put("memoryId", memoryId.toString());
        event.put("tenantId", tenantId.toString());
        event.put("userId", userId.toString());
        event.put("content", summary);
        event.put("memoryType", "SEMANTIC");
        event.put("sourceConversationId", conversationId.toString());
        event.put("sourceSessionId", conversationId.toString());
        event.put("embeddingModelVersion", embeddingModelVersion);
        event.put("embeddingDimension", embeddingDimension);
        event.put("timestamp", Instant.now().toString());

        try {
            var future = kafkaTemplate.send("memory.ingested", memoryId.toString(), event);
            if (future != null) {
                future.whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to publish memory.ingested for semantic memoryId={}", memoryId, ex);
                    }
                });
            }
        } catch (Exception e) {
            log.error("Failed to enqueue memory.ingested for semantic memoryId={}", memoryId, e);
        }
    }

    public record MemoryContent(UUID memoryId, String content) {}

    public record SummaryResult(UUID memoryId, String summary, int sourceMemoryCount) {}
}
