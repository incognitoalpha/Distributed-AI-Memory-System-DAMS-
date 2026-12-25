package com.aimemory.embedding.service;

import com.aimemory.shared.nlp.TextAnalysis;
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
 * <p>Provider selection via {@code embedding.provider} (or the legacy
 * {@code openai.api.enabled} / {@code ollama.enabled} flags):</p>
 * <ul>
 *   <li>{@code local} (default): deterministic, dependency-free hashed embedding using
 *       lexical features, character trigrams, word bigrams and a curated semantic concept
 *       lexicon (see {@link TextAnalysis#hashedEmbedding}). Works offline.</li>
 *   <li>{@code ollama}: local neural embeddings from a running Ollama instance
 *       (for example {@code nomic-embed-text}, 768 dimensions). Falls back to local
 *       hashing on failure.</li>
 *   <li>{@code openai}: OpenAI embeddings API. Falls back to local hashing on failure.</li>
 * </ul>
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

    @Value("${embedding.provider:auto}")
    private String embeddingProvider;

    @Value("${ollama.enabled:false}")
    private boolean ollamaEnabled;

    @Value("${ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${ollama.embedding-model:}")
    private String ollamaEmbeddingModel;

    @Value("${ollama.timeout-seconds:30}")
    private int ollamaTimeoutSeconds;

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
    @CircuitBreaker(name = "openai", fallbackMethod = "generateLocalFallback")
    public EmbeddingResult generateEmbedding(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Text to embed must not be null or blank");
        }
        log.debug("Generating embedding for text (length={})", text.length());

        try {
            ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();
            String provider = resolveProvider();
            List<Double> vector;
            if ("ollama".equals(provider)) {
                vector = callOllama(text, model);
            } else if ("openai".equals(provider)) {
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

    private String resolveProvider() {
        String configured = embeddingProvider != null ? embeddingProvider.trim().toLowerCase(Locale.ROOT) : "";
        if (!configured.isEmpty() && !"auto".equals(configured)) {
            return configured;
        }
        if (openaiEnabled && openaiApiKey != null && !openaiApiKey.isBlank()) {
            return "openai";
        }
        if (ollamaEnabled) {
            return "ollama";
        }
        return "local";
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
        return toVector(embedding, "OpenAI");
    }

    private List<Double> callOllama(String text, ModelVersionRegistry.ModelInfo model) throws Exception {
        String ollamaModel = (ollamaEmbeddingModel != null && !ollamaEmbeddingModel.isBlank())
                ? ollamaEmbeddingModel.trim()
                : model.modelName();
        String baseUrl = ollamaBaseUrl.endsWith("/")
                ? ollamaBaseUrl.substring(0, ollamaBaseUrl.length() - 1)
                : ollamaBaseUrl;
        String body = objectMapper.writeValueAsString(Map.of(
                "model", ollamaModel,
                "prompt", text
        ));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/embeddings"))
                .timeout(Duration.ofSeconds(Math.max(1, ollamaTimeoutSeconds)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Ollama embeddings request failed with status "
                    + response.statusCode() + ": " + response.body());
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode embedding = root.path("embedding");
        if (!embedding.isArray() || embedding.isEmpty()) {
            embedding = root.path("embeddings").path(0);
        }
        return toVector(embedding, "Ollama");
    }

    private static List<Double> toVector(JsonNode embedding, String provider) {
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException(provider + " response did not contain an embedding");
        }
        List<Double> vector = new ArrayList<>(embedding.size());
        for (JsonNode value : embedding) {
            vector.add(value.asDouble());
        }
        return vector;
    }

    /**
     * Legacy fallback method retained for compatibility. Returns an unsuccessful empty
     * result when called directly.
     */
    public EmbeddingResult generateEmbeddingFallback(String text, Throwable t) {
        log.warn("Embedding generation fallback triggered: {}", t.getMessage());
        ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();
        return new EmbeddingResult(
                UUID.randomUUID(),
                List.of(),
                model.modelName(),
                model.modelVersion(),
                model.dimension(),
                false
        );
    }

    /**
     * Circuit-breaker fallback: deterministically hash locally so a configured remote
     * provider outage does not drop embeddings from the pipeline.
     */
    public EmbeddingResult generateLocalFallback(String text, Throwable t) {
        log.warn("Remote embedding provider failed ({}); using local hashed embedding fallback",
                t.getMessage());
        ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();
        List<Double> vector = generateLocalEmbedding(text != null ? text : "", model.dimension());
        return new EmbeddingResult(
                UUID.randomUUID(),
                vector,
                model.modelName(),
                model.modelVersion(),
                vector.size(),
                true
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
     * Deterministic local embedding with lexical, bigram, char-trigram and curated concept
     * features. Similar texts (including concept aliases such as live/reside or
     * prefer/favorite) produce similar normalized vectors, making hybrid retrieval work
     * without an external embedding provider.
     */
    private List<Double> generateLocalEmbedding(String text, int dimension) {
        return TextAnalysis.hashedEmbedding(text, Math.max(1, dimension));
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
