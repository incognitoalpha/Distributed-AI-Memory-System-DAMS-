package com.aimemory.retrieval.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HTTP client for OpenSearch BM25 indexing and search.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class OpenSearchClient {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchClient.class);

    private final String baseUrl;
    private final String indexName;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final AtomicBoolean indexReady = new AtomicBoolean(false);

    @Autowired
    public OpenSearchClient(
            @Value("${opensearch.host:localhost}") String host,
            @Value("${opensearch.port:9200}") int port,
            @Value("${opensearch.scheme:http}") String scheme,
            @Value("${opensearch.index:memories}") String indexName) {
        this.baseUrl = scheme + "://" + host + ":" + port;
        this.indexName = indexName;
    }

    public OpenSearchClient(String host, int port) {
        this(host, port, "http", "memories");
    }

    public boolean isAvailable() {
        try {
            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/_cluster/health"))
                            .timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Creates the memories index with explicit mappings if it does not exist.
     */
    public void ensureIndex() {
        if (indexReady.get()) {
            return;
        }
        synchronized (this) {
            if (indexReady.get()) {
                return;
            }
            try {
                HttpResponse<String> head = httpClient.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/" + indexName))
                                .timeout(Duration.ofSeconds(5))
                                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (head.statusCode() == 200) {
                    indexReady.set(true);
                    return;
                }
                Map<String, Object> properties = new LinkedHashMap<>();
                properties.put("memoryId", Map.of("type", "keyword"));
                properties.put("tenantId", Map.of("type", "keyword"));
                properties.put("userId", Map.of("type", "keyword"));
                properties.put("content", Map.of("type", "text"));
                properties.put("memoryType", Map.of("type", "keyword"));
                properties.put("sourceConversationId", Map.of("type", "keyword"));
                properties.put("version", Map.of("type", "integer"));
                properties.put("importanceScore", Map.of("type", "double"));
                Map<String, Object> body = Map.of("mappings", Map.of("properties", properties));

                HttpRequest create = HttpRequest.newBuilder(URI.create(baseUrl + "/" + indexName))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();
                HttpResponse<String> created = httpClient.send(create, HttpResponse.BodyHandlers.ofString());
                if (created.statusCode() >= 200 && created.statusCode() < 300) {
                    log.info("Created OpenSearch index {}", indexName);
                    indexReady.set(true);
                } else if (created.statusCode() == 400
                        && created.body() != null
                        && created.body().contains("resource_already_exists_exception")) {
                    indexReady.set(true);
                } else {
                    log.warn("Failed to create OpenSearch index {}: status={} body={}",
                            indexName, created.statusCode(), created.body());
                }
            } catch (Exception e) {
                log.warn("OpenSearch index check failed: {}", e.getMessage());
            }
        }
    }

    /**
     * Indexes or replaces a memory document.
     */
    public boolean index(MemoryDocument doc) {
        if (doc == null) {
            return false;
        }
        ensureIndex();
        try {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("memoryId", doc.memoryId().toString());
            source.put("tenantId", doc.tenantId().toString());
            source.put("userId", doc.userId().toString());
            source.put("content", doc.content());
            source.put("memoryType", doc.memoryType());
            source.put("sourceConversationId", doc.sourceConversationId() != null
                    ? doc.sourceConversationId().toString() : null);
            source.put("version", doc.version());
            source.put("importanceScore", doc.importanceScore());

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/" + indexName + "/_doc/" + doc.memoryId() + "?refresh=true"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(source)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            log.warn("OpenSearch index failed: status={} body={}", response.statusCode(), response.body());
            return false;
        } catch (Exception e) {
            log.warn("OpenSearch index failed for memoryId={}: {}", doc.memoryId(), e.getMessage());
            return false;
        }
    }

    /**
     * Runs a BM25 multi_match query filtered to the tenant and user.
     */
    public List<MemoryHit> search(String query, UUID tenantId, UUID userId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        ensureIndex();
        try {
            List<Object> filters = List.of(
                    Map.of("term", Map.of("tenantId", tenantId.toString())),
                    Map.of("term", Map.of("userId", userId.toString()))
            );
            Map<String, Object> boolQuery = new LinkedHashMap<>();
            boolQuery.put("filter", filters);
            if (query != null && !query.isBlank()) {
                boolQuery.put("must", List.of(
                        Map.of("multi_match", Map.of(
                                "query", query,
                                "fields", List.of("content"),
                                "fuzziness", "AUTO"
                        ))
                ));
            } else {
                boolQuery.put("must", List.of(Map.of("match_all", Map.of())));
            }
            Map<String, Object> body = Map.of(
                    "size", limit,
                    "query", Map.of("bool", boolQuery)
            );
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/" + indexName + "/_search"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("OpenSearch search failed: status={} body={}", response.statusCode(), response.body());
                return List.of();
            }
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode hitsNode = root.path("hits").path("hits");
            List<MemoryHit> hits = new ArrayList<>();
            if (hitsNode.isArray()) {
                for (JsonNode hit : hitsNode) {
                    JsonNode source = hit.path("_source");
                    double rawScore = hit.path("_score").asDouble(0.0);
                    double normalized = rawScore > 0.0 ? rawScore / (rawScore + 1.0) : 0.0;
                    UUID memoryId = UUID.fromString(source.path("memoryId").asText());
                    UUID conversationId = source.hasNonNull("sourceConversationId")
                            ? UUID.fromString(source.path("sourceConversationId").asText()) : null;
                    hits.add(new MemoryHit(
                            memoryId,
                            source.path("content").asText(),
                            normalized,
                            source.path("memoryType").asText("EPISODIC"),
                            conversationId,
                            source.path("version").asInt(1),
                            source.path("importanceScore").asDouble(0.0)
                    ));
                }
            }
            return hits;
        } catch (Exception e) {
            log.warn("OpenSearch search failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Deletes a single memory document by ID.
     */
    public boolean deleteById(UUID memoryId) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/" + indexName + "/_doc/" + memoryId + "?refresh=true"))
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() < 300 || response.statusCode() == 404;
        } catch (Exception e) {
            log.warn("OpenSearch delete failed for memoryId={}: {}", memoryId, e.getMessage());
            return false;
        }
    }

    /**
     * Deletes all memory documents for a user (GDPR erasure).
     */
    public boolean deleteByUser(UUID tenantId, UUID userId) {
        try {
            Map<String, Object> body = Map.of(
                    "query", Map.of("bool", Map.of("filter", List.of(
                            Map.of("term", Map.of("tenantId", tenantId.toString())),
                            Map.of("term", Map.of("userId", userId.toString()))
                    )))
            );
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/" + indexName + "/_delete_by_query?refresh=true"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            log.warn("OpenSearch delete-by-user failed: {}", e.getMessage());
            return false;
        }
    }
}
