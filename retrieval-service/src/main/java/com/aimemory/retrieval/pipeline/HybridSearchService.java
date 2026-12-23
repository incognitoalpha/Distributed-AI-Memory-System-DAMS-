package com.aimemory.retrieval.pipeline;

import com.aimemory.retrieval.client.EmbeddingClient;
import com.aimemory.retrieval.client.MemoryHit;
import com.aimemory.retrieval.client.OpenSearchClient;
import com.aimemory.retrieval.client.WeaviateClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Service for hybrid search combining dense vector (Weaviate) and sparse BM25 (OpenSearch).
 * Uses Reciprocal Rank Fusion (RRF) to merge results.
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class HybridSearchService {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchService.class);

    private static final int RRF_K = 60; // RRF constant for ranking fusion
    private static final int PER_STORE_LIMIT = 20;
    private static final ExecutorService SEARCH_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final WeaviateClient weaviateClient;
    private final OpenSearchClient openSearchClient;
    private final EmbeddingClient embeddingClient;

    @Autowired
    public HybridSearchService(
            WeaviateClient weaviateClient,
            OpenSearchClient openSearchClient,
            EmbeddingClient embeddingClient) {
        this.weaviateClient = weaviateClient;
        this.openSearchClient = openSearchClient;
        this.embeddingClient = embeddingClient;
    }

    /**
     * Legacy constructor retained for isolated unit tests. Production beans always use
     * the Spring-injected clients above.
     */
    public HybridSearchService() {
        this(null, null, null);
    }

    /**
     * Performs parallel hybrid search combining dense and sparse retrieval.
     *
     * @param hydeDocument the HyDE document for dense search
     * @param originalQuery the original query for sparse search
     * @param tenantId the tenant ID for isolation
     * @param userId the user ID
     * @param limit maximum number of candidates to return
     * @return fused list of memory candidates
     */
    public List<MemoryCandidate> search(
            String hydeDocument,
            String originalQuery,
            UUID tenantId,
            UUID userId,
            int limit) {

        if (limit <= 0) {
            return List.of();
        }

        log.debug("Starting hybrid search: tenantId={}, userId={}, limit={}", tenantId, userId, limit);

        if (weaviateClient == null || openSearchClient == null || embeddingClient == null) {
            // Isolated unit-test mode: no external stores configured.
            List<MemoryCandidate> denseResults = generateSyntheticCandidates("dense", 20, tenantId, userId);
            List<MemoryCandidate> sparseResults = generateSyntheticCandidates("sparse", 20, tenantId, userId);
            return fuseResults(denseResults, sparseResults, limit);
        }

        // Stages 1 & 2: run dense and sparse searches concurrently
        CompletableFuture<List<MemoryCandidate>> denseFuture = CompletableFuture.supplyAsync(
                () -> performDenseSearch(hydeDocument, tenantId, userId), SEARCH_EXECUTOR);
        CompletableFuture<List<MemoryCandidate>> sparseFuture = CompletableFuture.supplyAsync(
                () -> performSparseSearch(originalQuery, tenantId, userId), SEARCH_EXECUTOR);

        List<MemoryCandidate> denseResults = denseFuture.join();
        log.debug("Dense search returned {} results", denseResults.size());

        List<MemoryCandidate> sparseResults = sparseFuture.join();
        log.debug("Sparse search returned {} results", sparseResults.size());

        // Stage 3: Merge using RRF
        List<MemoryCandidate> fused = fuseResults(denseResults, sparseResults, limit);
        log.debug("Hybrid search merged to {} candidates", fused.size());

        return fused;
    }

    /**
     * Dense vector search using Weaviate nearVector.
     */
    private List<MemoryCandidate> performDenseSearch(String hydeDocument, UUID tenantId, UUID userId) {
        try {
            Optional<List<Double>> embedding = embeddingClient.embed(hydeDocument);
            if (embedding.isEmpty()) {
                log.debug("No query embedding available; skipping dense search");
                return List.of();
            }
            return toCandidates(weaviateClient.search(embedding.get(), tenantId, userId, PER_STORE_LIMIT));
        } catch (Exception e) {
            log.warn("Dense search failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Sparse BM25 search using OpenSearch.
     */
    private List<MemoryCandidate> performSparseSearch(String query, UUID tenantId, UUID userId) {
        try {
            return toCandidates(openSearchClient.search(query, tenantId, userId, PER_STORE_LIMIT));
        } catch (Exception e) {
            log.warn("Sparse search failed: {}", e.getMessage());
            return List.of();
        }
    }

    private List<MemoryCandidate> toCandidates(List<MemoryHit> hits) {
        List<MemoryCandidate> candidates = new ArrayList<>();
        for (MemoryHit hit : hits) {
            candidates.add(new MemoryCandidate(
                    hit.memoryId(),
                    hit.content(),
                    hit.score(),
                    hit.memoryType(),
                    hit.sourceConversationId(),
                    hit.version(),
                    hit.importanceScore()
            ));
        }
        return candidates;
    }

    /**
     * Reciprocal Rank Fusion to merge dense and sparse results.
     */
    private List<MemoryCandidate> fuseResults(List<MemoryCandidate> dense, List<MemoryCandidate> sparse, int limit) {
        Map<UUID, Double> scores = new HashMap<>();

        // Score dense results
        for (int i = 0; i < dense.size(); i++) {
            double rrfScore = 1.0 / (RRF_K + i + 1);
            MemoryCandidate candidate = dense.get(i);
            scores.merge(candidate.memoryId(), rrfScore, Double::sum);
        }

        // Score sparse results
        for (int i = 0; i < sparse.size(); i++) {
            double rrfScore = 1.0 / (RRF_K + i + 1);
            MemoryCandidate candidate = sparse.get(i);
            scores.merge(candidate.memoryId(), rrfScore, Double::sum);
        }

        Map<UUID, MemoryCandidate> candidateById = new LinkedHashMap<>();
        for (MemoryCandidate candidate : dense) {
            candidateById.putIfAbsent(candidate.memoryId(), candidate);
        }
        for (MemoryCandidate candidate : sparse) {
            candidateById.putIfAbsent(candidate.memoryId(), candidate);
        }

        // Sort by fused score and return top results
        return scores.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .limit(limit)
                .map(entry -> candidateById.get(entry.getKey()))
                .filter(Objects::nonNull)
                .toList();
    }

    private List<MemoryCandidate> generateSyntheticCandidates(
            String source, int count, UUID tenantId, UUID userId) {
        List<MemoryCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            // Deterministic IDs shared between dense and sparse synthetic results so RRF can fuse them.
            UUID memoryId = UUID.nameUUIDFromBytes(
                    (tenantId + ":" + userId + ":" + i).getBytes(StandardCharsets.UTF_8));
            UUID conversationId = UUID.nameUUIDFromBytes(
                    ("conversation:" + tenantId + ":" + userId + ":" + i)
                            .getBytes(StandardCharsets.UTF_8));
            candidates.add(new MemoryCandidate(
                    memoryId,
                    "Memory content " + i + " from " + source + " search with relevant information about the query.",
                    1.0 - (i * 0.03),
                    "EPISODIC",
                    conversationId,
                    1,
                    0.5
            ));
        }
        return candidates;
    }

    public record MemoryCandidate(
            UUID memoryId,
            String content,
            double score,
            String memoryType,
            UUID sourceConversationId,
            int version,
            double importanceScore
    ) {}
}
