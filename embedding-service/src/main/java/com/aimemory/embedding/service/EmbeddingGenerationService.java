package com.aimemory.embedding.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Service for generating vector embeddings.
 *
 * <p>When OpenAI is enabled via {@code openai.api.enabled=true} and an API key is
 * configured, the text is embedded through the OpenAI embeddings endpoint. Otherwise a
 * deterministic local bag-of-words hashed embedding is produced so the full pipeline can
 * run without external credentials.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class EmbeddingGenerationService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingGenerationService.class);

    @Value("${openai.api.key:${OPENAI_API_KEY:}}")
    private String openaiApiKey;

    @Value("${openai.api.enabled:false}")
    private boolean openaiEnabled;

    @Value("${openai.api.url:https://api.openai.com/v1/embeddings}")
    private String openaiApiUrl;

    @Value("${embedding.model.name:text-embedding-3-small}")
    private String modelName;

    private final ModelVersionRegistry modelRegistry;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public EmbeddingGenerationService(ModelVersionRegistry modelRegistry) {
        this.modelRegistry = modelRegistry;
    }

    /**
     * Generates an embedding vector for the given text.
     * Uses circuit breaker to handle embedding provider failures gracefully.
     *
     * @param text the text to embed
     * @return embedding result with vector and metadata
     */
    @CircuitBreaker(name = "openai", fallbackMethod = "generateEmbeddingFallback")
    public EmbeddingResult generateEmbedding(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Text to embed must not be null or blank");
        }
        log.debug("Generating embedding for text (length={})", text.length());

        try {
            ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();
            List<Double> vector;
            if (openaiEnabled && openaiApiKey != null && !openaiApiKey.isBlank()) {
                vector = callOpenAi(text);
            } else {
                vector = generateLocalEmbedding(text, model.dimension());
            }

            return new EmbeddingResult(
                    UUID.randomUUID(),
                    vector,
                    model.modelName(),
                    model.modelVersion(),
                    vector.size(),
                    true
            );
        } catch (Exception e) {
            log.error("Failed to generate embedding: {}", e.getMessage());
            throw new EmbeddingGenerationException("Failed to generate embedding", e);
        }
    }

    private List<Double> callOpenAi(String text) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "model", modelName != null ? modelName : modelRegistry.getActiveModel().modelName(),
                "input", text
        ));
        HttpRequest request = HttpRequest.newBuilder(URI.create(openaiApiUrl))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + openaiApiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("OpenAI embeddings request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode embedding = root.path("data").path(0).path("embedding");
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException("OpenAI response did not contain an embedding");
        }
        List<Double> vector = new ArrayList<>(embedding.size());
        for (JsonNode value : embedding) {
            vector.add(value.asDouble());
        }
        return vector;
    }

    /**
     * Fallback method when the embedding provider is unavailable.
     */
    public EmbeddingResult generateEmbeddingFallback(String text, Throwable t) {
        log.warn("Embedding generation fallback triggered: {}", t.getMessage());
        // Return empty embedding - downstream can handle gracefully
        ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();
        return new EmbeddingResult(
                UUID.randomUUID(),
                List.of(), // Empty vector
                model.modelName(),
                model.modelVersion(),
                model.dimension(),
                false
        );
    }

    /**
     * Batch generates embeddings for multiple texts.
     */
    public List<EmbeddingResult> generateEmbeddings(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        return texts.stream()
                .map(this::generateEmbedding)
                .toList();
    }

    /**
     * Deterministic local embedding using hashed bag-of-words features. Similar texts share
     * tokens and therefore produce similar normalized vectors, which makes local hybrid
     * retrieval work without an external embedding provider.
     */
    private List<Double> generateLocalEmbedding(String text, int dimension) {
        int dim = Math.max(1, dimension);
        double[] vector = new double[dim];
        String[] tokens = text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+");
        int tokenCount = 0;
        for (String token : tokens) {
            if (token.isBlank()) {
                continue;
            }
            tokenCount++;
            int hash = token.hashCode();
            int index = Math.floorMod(hash, dim);
            double sign = ((hash >>> 16) & 1) == 0 ? 1.0 : -1.0;
            vector[index] += sign;
        }
        if (tokenCount == 0) {
            vector[Math.floorMod(text.hashCode(), dim)] = 1.0;
        }

        double norm = 0.0;
        for (double v : vector) {
            norm += v * v;
        }
        norm = Math.sqrt(norm);
        List<Double> result = new ArrayList<>(dim);
        if (norm > 0.0) {
            for (double v : vector) {
                result.add(v / norm);
            }
        } else {
            for (int i = 0; i < dim; i++) {
                result.add(i == 0 ? 1.0 : 0.0);
            }
        }
        return result;
    }

    public record EmbeddingResult(
            UUID requestId,
            List<Double> vector,
            String modelName,
            String modelVersion,
            int dimension,
            boolean success
    ) {
        public int getVectorSize() {
            return vector.size();
        }
    }

    public static class EmbeddingGenerationException extends RuntimeException {
        public EmbeddingGenerationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
