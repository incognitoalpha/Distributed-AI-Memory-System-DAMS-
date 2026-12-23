package com.aimemory.embedding.api;

import com.aimemory.embedding.service.EmbeddingGenerationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * REST API for on-demand embedding generation.
 * Used by the retrieval service to embed HyDE query documents in the same
 * vector space as stored memories.
 *
 * @author agent
 * @since 1.0.0
 */
@RestController
@RequestMapping("/api/v1/embeddings")
public class EmbeddingApiController {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingApiController.class);

    private final EmbeddingGenerationService generationService;

    public EmbeddingApiController(EmbeddingGenerationService generationService) {
        this.generationService = generationService;
    }

    /**
     * Generates an embedding vector for the supplied text.
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> embed(@RequestBody EmbeddingRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new IllegalArgumentException("Text must not be null or blank");
        }

        EmbeddingGenerationService.EmbeddingResult result = generationService.generateEmbedding(request.text());
        log.debug("Generated embedding: model={} v{} dimension={} success={}",
                result.modelName(), result.modelVersion(), result.dimension(), result.success());

        return ResponseEntity.ok(Map.of(
                "vector", result.vector(),
                "modelName", result.modelName(),
                "modelVersion", result.modelVersion(),
                "dimension", result.dimension(),
                "success", result.success()
        ));
    }

    public record EmbeddingRequest(String text) {
    }
}
