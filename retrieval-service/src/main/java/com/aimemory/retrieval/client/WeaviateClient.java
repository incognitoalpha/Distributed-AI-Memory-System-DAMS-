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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HTTP client for Weaviate vector storage and nearVector search.
 * Uses a single multi-tenant class filtered by tenantId and userId.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class WeaviateClient {

    private static final Logger log = LoggerFactory.getLogger(WeaviateClient.class);

    private final String baseUrl;
    private final String className;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final AtomicBoolean schemaReady = new AtomicBoolean(false);

    @Autowired
    public WeaviateClient(
            @Value("${weaviate.host:localhost}") String host,
            @Value("${weaviate.port:8089}") int port,
            @Value("${weaviate.scheme:http}") String scheme,
            @Value("${weaviate.class-name:Memory}") String className) {
        this.baseUrl = scheme + "://" + host + ":" + port;
        this.className = className;
    }

    public WeaviateClient(String host, int port) {
        this(host, port, "http", "Memory");
    }

    public boolean isAvailable() {
        try {
            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/v1/.well-known/ready"))
                            .timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Ensures the Memory class exists in the Weaviate schema.
     */
    public void ensureSchema() {
        if (schemaReady.get()) {
            return;
        }
        synchronized (this) {
            if (schemaReady.get()) {
                return;
            }
            try {
                HttpResponse<String> check = httpClient.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/v1/schema/" + className))
                                .timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (check.statusCode() == 200) {
                    schemaReady.set(true);
                    return;
                }
                if (check.statusCode() == 404) {
                    Map<String, Object> classDef = new LinkedHashMap<>();
                    classDef.put("class", className);
                    classDef.put("vectorizer", "none");
                    classDef.put("properties", List.of(
                            Map.of("name", "memoryId", "dataType", List.of("text")),
                            Map.of("name", "tenantId", "dataType", List.of("text")),
                            Map.of("name", "userId", "dataType", List.of("text")),
                            Map.of("name", "content", "dataType", List.of("text")),
                            Map.of("name", "memoryType", "dataType", List.of("text")),
                            Map.of("name", "sourceConversationId", "dataType", List.of("text")),
                            Map.of("name", "version", "dataType", List.of("int")),
                            Map.of("name", "importanceScore", "dataType", List.of("number"))
                    ));
                    HttpRequest create = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/schema"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(classDef)))
                            .build();
                    HttpResponse<String> created = httpClient.send(create, HttpResponse.BodyHandlers.ofString());
                    if (created.statusCode() >= 200 && created.statusCode() < 300) {
                        log.info("Created Weaviate class {}", className);
                        schemaReady.set(true);
                    } else {
                        log.warn("Failed to create Weaviate class {}: status={} body={}",
                                className, created.statusCode(), created.body());
                    }
                }
            } catch (Exception e) {
                log.warn("Weaviate schema check failed: {}", e.getMessage());
            }
        }
    }

    /**
     * Creates or replaces a memory object with its embedding vector.
     */
    public boolean upsert(MemoryDocument doc, List<Double> vector) {
        if (doc == null || vector == null || vector.isEmpty()) {
            return false;
        }
        ensureSchema();
        try {
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("memoryId", doc.memoryId().toString());
            properties.put("tenantId", doc.tenantId().toString());
            properties.put("userId", doc.userId().toString());
            properties.put("content", doc.content());
            properties.put("memoryType", doc.memoryType());
            properties.put("sourceConversationId", doc.sourceConversationId() != null
                    ? doc.sourceConversationId().toString() : null);
            properties.put("version", doc.version());
            properties.put("importanceScore", doc.importanceScore());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("class", className);
            body.put("id", doc.memoryId().toString());
            body.put("properties", properties);
            body.put("vector", vector);

            String payload = objectMapper.writeValueAsString(body);
            HttpRequest put = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/v1/objects/" + className + "/" + doc.memoryId()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> response = httpClient.send(put, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            // Weaviate returns 404/405/500 when the object does not exist yet; create it instead.
            HttpRequest post = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/objects"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> created = httpClient.send(post, HttpResponse.BodyHandlers.ofString());
            if (created.statusCode() >= 200 && created.statusCode() < 300) {
                return true;
            }
            log.warn("Weaviate upsert failed: putStatus={} postStatus={} body={}",
                    response.statusCode(), created.statusCode(), created.body());
            return false;
        } catch (Exception e) {
            log.warn("Weaviate upsert failed for memoryId={}: {}", doc.memoryId(), e.getMessage());
            return false;
        }
    }

    /**
     * Performs nearVector search filtered to the tenant and user.
     */
    public List<MemoryHit> search(List<Double> vector, UUID tenantId, UUID userId, int limit) {
        if (vector == null || vector.isEmpty() || limit <= 0) {
            return List.of();
        }
        ensureSchema();
        try {
            String graphql = "query($vector: [Float!]!) { Get { " + className
                    + "(nearVector: {vector: $vector}, where: {operator: And, operands: ["
                    + "{path: [\"tenantId\"], operator: Equal, valueText: \"" + tenantId + "\"},"
                    + "{path: [\"userId\"], operator: Equal, valueText: \"" + userId + "\"}]}, "
                    + "limit: " + limit + ") { memoryId content memoryType sourceConversationId "
                    + "version importanceScore _additional { distance } } } }";

            Map<String, Object> body = new HashMap<>();
            body.put("query", graphql);
            body.put("variables", Map.of("vector", vector));

            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/graphql"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Weaviate search failed: status={} body={}", response.statusCode(), response.body());
                return List.of();
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (root.has("errors")) {
                log.warn("Weaviate GraphQL errors: {}", root.get("errors"));
                return List.of();
            }
            JsonNode items = root.path("data").path("Get").path(className);
            List<MemoryHit> hits = new ArrayList<>();
            if (items.isArray()) {
                for (JsonNode item : items) {
                    UUID memoryId = UUID.fromString(item.path("memoryId").asText());
                    UUID conversationId = item.hasNonNull("sourceConversationId")
                            ? UUID.fromString(item.path("sourceConversationId").asText()) : null;
                    double distance = item.path("_additional").has("distance")
                            ? item.path("_additional").path("distance").asDouble() : 1.0;
                    double score = Math.max(0.0, Math.min(1.0, 1.0 - distance));
                    hits.add(new MemoryHit(
                            memoryId,
                            item.path("content").asText(),
                            score,
                            item.path("memoryType").asText("EPISODIC"),
                            conversationId,
                            item.path("version").asInt(1),
                            item.path("importanceScore").asDouble(0.0)
                    ));
                }
            }
            return hits;
        } catch (Exception e) {
            log.warn("Weaviate search failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Deletes a single memory object by ID.
     */
    public boolean deleteById(UUID memoryId) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/v1/objects/" + className + "/" + memoryId))
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() < 300 || response.statusCode() == 404;
        } catch (Exception e) {
            log.warn("Weaviate delete failed for memoryId={}: {}", memoryId, e.getMessage());
            return false;
        }
    }

    /**
     * Deletes all memory objects belonging to a user (GDPR erasure).
     */
    public boolean deleteByUser(UUID tenantId, UUID userId) {
        try {
            Map<String, Object> where = new LinkedHashMap<>();
            where.put("operator", "And");
            where.put("operands", List.of(
                    Map.of("path", List.of("tenantId"), "operator", "Equal",
                            "valueText", tenantId.toString()),
                    Map.of("path", List.of("userId"), "operator", "Equal",
                            "valueText", userId.toString())
            ));
            Map<String, Object> body = Map.of(
                    "match", Map.of("class", className, "where", where)
            );
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/batch/objects"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            log.warn("Weaviate delete-by-user failed: {}", e.getMessage());
            return false;
        }
    }
}
