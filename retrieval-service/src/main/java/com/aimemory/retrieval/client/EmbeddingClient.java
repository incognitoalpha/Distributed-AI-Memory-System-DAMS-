package com.aimemory.retrieval.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * HTTP client for the embedding service, used to embed query documents
 * in the same vector space as stored memories.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);

    private final String baseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public EmbeddingClient(@Value("${embedding.service.url:http://localhost:8084}") String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /**
     * Requests an embedding vector for the supplied text.
     */
    public Optional<List<Double>> embed(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            String body = objectMapper.writeValueAsString(Map.of("text", text));
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/embeddings"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Embedding service request failed: status={}", response.statusCode());
                return Optional.empty();
            }
            JsonNode vectorNode = objectMapper.readTree(response.body()).path("vector");
            if (!vectorNode.isArray() || vectorNode.isEmpty()) {
                return Optional.empty();
            }
            List<Double> vector = new ArrayList<>(vectorNode.size());
            for (JsonNode value : vectorNode) {
                vector.add(value.asDouble());
            }
            return Optional.of(vector);
        } catch (Exception e) {
            log.warn("Embedding service call failed: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
