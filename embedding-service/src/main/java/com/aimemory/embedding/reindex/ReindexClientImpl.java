package com.aimemory.embedding.reindex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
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

/**
 * Updates Weaviate vectors during batch reindexing.
 *
 * <p>Tries a partial PATCH of the object vector first; if Weaviate rejects it (for
 * example the object was never created), it falls back to a full PUT built from the
 * canonical PostgreSQL memory row, and finally to POST create.</p>
 */
@Component
public class ReindexClientImpl implements ReindexBatchJob.ReindexClient {

    private static final Logger log = LoggerFactory.getLogger(ReindexClientImpl.class);

    private final String baseUrl;
    private final String className;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public ReindexClientImpl(
            @Value("${weaviate.host:localhost}") String host,
            @Value("${weaviate.port:8089}") int port,
            @Value("${weaviate.scheme:http}") String scheme,
            @Value("${weaviate.class-name:Memory}") String className,
            JdbcTemplate jdbcTemplate) {
        this.baseUrl = scheme + "://" + host + ":" + port;
        this.className = className;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void updateVector(UUID memoryId, UUID tenantId, List<Double> vector) {
        if (memoryId == null || tenantId == null || vector == null || vector.isEmpty()) {
            throw new IllegalArgumentException("memoryId, tenantId and vector are required");
        }
        log.debug("Updating vector for memoryId={} tenantId={} dimension={}",
                memoryId, tenantId, vector.size());

        if (patchVector(memoryId, vector)) {
            return;
        }
        if (putFullObject(memoryId, tenantId, vector)) {
            return;
        }
        if (postFullObject(memoryId, tenantId, vector)) {
            return;
        }
        throw new IllegalStateException("Weaviate vector update failed for memoryId=" + memoryId);
    }

    private boolean patchVector(UUID memoryId, List<Double> vector) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("class", className);
            body.put("id", memoryId.toString());
            body.put("vector", vector);
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/v1/objects/" + className + "/" + memoryId))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.debug("PATCHed Weaviate vector for memoryId={}", memoryId);
                return true;
            }
            log.debug("Weaviate PATCH vector returned status={} for memoryId={}: {}",
                    response.statusCode(), memoryId, response.body());
            return false;
        } catch (Exception e) {
            log.debug("Weaviate PATCH vector failed for memoryId={}: {}", memoryId, e.getMessage());
            return false;
        }
    }

    private boolean putFullObject(UUID memoryId, UUID tenantId, List<Double> vector) {
        try {
            Map<String, Object> payload = buildFullPayload(memoryId, tenantId, vector);
            if (payload == null) {
                return false;
            }
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/v1/objects/" + className + "/" + memoryId))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            log.debug("Weaviate PUT object returned status={} for memoryId={}: {}",
                    response.statusCode(), memoryId, response.body());
            return false;
        } catch (Exception e) {
            log.debug("Weaviate PUT object failed for memoryId={}: {}", memoryId, e.getMessage());
            return false;
        }
    }

    private boolean postFullObject(UUID memoryId, UUID tenantId, List<Double> vector) {
        try {
            Map<String, Object> payload = buildFullPayload(memoryId, tenantId, vector);
            if (payload == null) {
                return false;
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/objects"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return true;
            }
            // The object may already exist in Weaviate.
            if (response.body() != null && response.body().contains("already exists")) {
                return true;
            }
            log.warn("Weaviate POST object failed for memoryId={}: status={} body={}",
                    memoryId, response.statusCode(), response.body());
            return false;
        } catch (Exception e) {
            log.warn("Weaviate POST object failed for memoryId={}: {}", memoryId, e.getMessage());
            return false;
        }
    }

    private Map<String, Object> buildFullPayload(
            UUID memoryId, UUID tenantId, List<Double> vector) throws Exception {
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "SELECT memory_id, tenant_id, user_id, content, memory_type, "
                        + "source_conversation_id, version, importance_score, soft_deleted "
                        + "FROM memories WHERE memory_id = ? AND tenant_id = ?",
                (rs, rowNum) -> {
                    Map<String, Object> properties = new LinkedHashMap<>();
                    properties.put("memoryId", rs.getString("memory_id"));
                    properties.put("tenantId", rs.getString("tenant_id"));
                    properties.put("userId", rs.getString("user_id"));
                    properties.put("content", rs.getString("content"));
                    properties.put("memoryType", rs.getString("memory_type"));
                    properties.put("sourceConversationId", rs.getString("source_conversation_id"));
                    properties.put("version", rs.getInt("version"));
                    properties.put("importanceScore", rs.getDouble("importance_score"));
                    return properties;
                },
                memoryId, tenantId);
        if (rows.isEmpty()) {
            log.warn("Cannot rebuild Weaviate object; memory row not found: memoryId={}", memoryId);
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("class", className);
        body.put("id", memoryId.toString());
        body.put("properties", rows.get(0));
        body.put("vector", vector);
        return body;
    }
}
