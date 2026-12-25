package com.aimemory.retrieval.pipeline;

import com.aimemory.shared.nlp.TextAnalysis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Hybrid relevance re-ranker for memory candidates.
 *
 * <p>Replaces plain keyword-overlap scoring with a deterministic blend of:</p>
 * <ul>
 *   <li>dense semantic similarity between query and memory content using the shared
 *       deterministic hashed embedding (lexical, bigram, character-trigram and concept
 *       features; see {@link TextAnalysis#hashedEmbedding});</li>
 *   <li>query-term coverage with light stemming and curated concept synonyms (for example
 *       "live" matches "reside" and "home");</li>
 *   <li>exact normalized phrase / bigram overlap;</li>
 *   <li>the original hybrid-search candidate score and memory importance as priors.</li>
 * </ul>
 *
 * <p>No external model is required, so re-ranking works offline. When a cross-encoder or
 * LLM reranker is added later it can be plugged in behind this service without changing
 * the retrieval pipeline contract.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class ReRankingService {

    private static final Logger log = LoggerFactory.getLogger(ReRankingService.class);

    private static final int EMBEDDING_DIMENSION = 384;

    private final double candidateWeight;
    private final double relevanceWeight;

    /**
     * Unit-test constructor with default weights.
     */
    public ReRankingService() {
        this(0.30, 0.70);
    }

    @Autowired
    public ReRankingService(
            @Value("${rerank.candidate-weight:0.30}") double candidateWeight,
            @Value("${rerank.relevance-weight:0.70}") double relevanceWeight) {
        double safeCandidate = Math.max(0.0, candidateWeight);
        double safeRelevance = Math.max(0.0, relevanceWeight);
        double total = safeCandidate + safeRelevance;
        if (total <= 0.0) {
            this.candidateWeight = 0.30;
            this.relevanceWeight = 0.70;
        } else {
            this.candidateWeight = safeCandidate / total;
            this.relevanceWeight = safeRelevance / total;
        }
    }

    /**
     * Re-ranks memory candidates using the hybrid semantic/feature relevance score.
     *
     * @param query      the original user query
     * @param candidates initial candidates from hybrid search
     * @return re-ranked list of memories, highest score first
     */
    public List<RankedMemory> reRank(String query, List<HybridSearchService.MemoryCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        String safeQuery = query != null ? query : "";
        log.debug("Re-ranking {} candidates for query: {}", candidates.size(),
                safeQuery.substring(0, Math.min(50, safeQuery.length())));

        List<Double> queryVector = TextAnalysis.hashedEmbedding(safeQuery, EMBEDDING_DIMENSION);
        List<String> queryTerms = TextAnalysis.contentTerms(safeQuery);
        Set<String> queryConcepts = TextAnalysis.expandConcepts(safeQuery);
        String normalizedQuery = TextAnalysis.normalize(safeQuery).trim();

        List<RankedMemory> ranked = candidates.stream()
                .map(candidate -> {
                    double relevance = calculateRelevanceScore(
                            candidate.content(), queryVector, queryTerms, queryConcepts, normalizedQuery);
                    double candidateScore = clamp01(candidate.score());
                    double prior = 0.02 * clamp01(candidate.importanceScore());
                    double finalScore = (candidateWeight * candidateScore)
                            + (relevanceWeight * relevance)
                            + prior;

                    return new RankedMemory(
                            candidate.memoryId(),
                            candidate.content(),
                            finalScore,
                            candidate.memoryType(),
                            candidate.sourceConversationId(),
                            candidate.version(),
                            candidate.importanceScore()
                    );
                })
                .sorted((a, b) -> Double.compare(b.score(), a.score()))
                .toList();

        log.debug("Re-ranking complete, top score: {}", ranked.get(0).score());
        return ranked;
    }

    private double calculateRelevanceScore(
            String content,
            List<Double> queryVector,
            List<String> queryTerms,
            Set<String> queryConcepts,
            String normalizedQuery) {
        if (content == null || content.isBlank()) {
            return 0.0;
        }

        String normalizedContent = TextAnalysis.normalize(content);

        // 1. Dense semantic similarity from the deterministic hashed embedding.
        List<Double> contentVector = TextAnalysis.hashedEmbedding(content, EMBEDDING_DIMENSION);
        double semantic = clamp01(TextAnalysis.cosineSimilarity(queryVector, contentVector));

        // 2. Query-term coverage with stemming and concept-synonym matching.
        double coverage;
        if (queryTerms.isEmpty()) {
            coverage = 0.0;
        } else {
            List<String> contentTerms = TextAnalysis.contentTerms(content);
            int matched = 0;
            for (String queryTerm : queryTerms) {
                for (String contentTerm : contentTerms) {
                    if (TextAnalysis.termsMatch(queryTerm, contentTerm)) {
                        matched++;
                        break;
                    }
                }
            }
            coverage = (double) matched / queryTerms.size();
        }

        // 3. Concept overlap (captures synonyms and related vocabulary).
        double conceptOverlap;
        if (queryConcepts.isEmpty()) {
            conceptOverlap = 0.0;
        } else {
            Set<String> contentConcepts = TextAnalysis.expandConcepts(content);
            Set<String> shared = new HashSet<>(queryConcepts);
            shared.retainAll(contentConcepts);
            conceptOverlap = (double) shared.size() / queryConcepts.size();
        }

        // 4. Exact normalized phrase match (strong signal for short memories).
        double phraseMatch = 0.0;
        if (normalizedQuery.length() >= 3 && normalizedContent.contains(normalizedQuery)) {
            phraseMatch = 1.0;
        } else if (queryTerms.size() >= 2 && hasAdjacentTermMatch(queryTerms, content)) {
            phraseMatch = 0.5;
        }

        // Weighted blend: dense similarity plus lexical/concept signals.
        double lexicalScore = (0.55 * coverage) + (0.25 * conceptOverlap) + (0.20 * phraseMatch);
        return clamp01((0.55 * semantic) + (0.45 * lexicalScore));
    }

    private static boolean hasAdjacentTermMatch(List<String> queryTerms, String content) {
        String lowerContent = " " + TextAnalysis.normalize(content) + " ";
        for (int i = 0; i + 1 < queryTerms.size(); i++) {
            String first = queryTerms.get(i);
            String second = queryTerms.get(i + 1);
            if (first.length() >= 3 && second.length() >= 3
                    && lowerContent.contains(first + " " + second)) {
                return true;
            }
        }
        return false;
    }

    private static double clamp01(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    public record RankedMemory(
            UUID memoryId,
            String content,
            double score,
            String memoryType,
            UUID sourceConversationId,
            int version,
            double importanceScore
    ) {}
}
