package com.aimemory.embedding.api;

import com.aimemory.embedding.reindex.ReindexJobLauncher;
import com.aimemory.embedding.service.ModelVersionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * REST controller for embedding model operations.
 *
 * @author agent
 * @since 1.0.0
 */
@RestController
@RequestMapping("/api/v1/embedding-models")
public class EmbeddingController {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingController.class);

    private final ModelVersionRegistry modelRegistry;
    private final ReindexJobLauncher reindexJobLauncher;

    public EmbeddingController(
            ModelVersionRegistry modelRegistry,
            ReindexJobLauncher reindexJobLauncher) {
        this.modelRegistry = modelRegistry;
        this.reindexJobLauncher = reindexJobLauncher;
    }

    /**
     * Returns the currently active embedding model.
     */
    @GetMapping("/current")
    public ResponseEntity<Map<String, Object>> getCurrentModel() {
        ModelVersionRegistry.ModelInfo model = modelRegistry.getActiveModel();

        return ResponseEntity.ok(Map.of(
                "modelName", model.modelName(),
                "modelVersion", model.modelVersion(),
                "fullVersion", model.getFullVersion(),
                "dimension", model.dimension(),
                "isActive", true
        ));
    }

    /**
     * Runs the batch reindex job synchronously against the active model.
     */
    @PostMapping("/reindex")
    public ResponseEntity<ReindexJobLauncher.ReindexJobStatus> triggerReindex() {
        log.info("Manual reindex requested");
        return ResponseEntity.ok(reindexJobLauncher.runReindex());
    }

    /**
     * Switches the active in-memory embedding model and publishes reindex.triggered.
     */
    @PostMapping("/switch")
    public ResponseEntity<Map<String, Object>> switchModel(
            @RequestBody SwitchModelRequest request) {
        if (request == null || request.modelName() == null || request.modelName().isBlank()
                || request.modelVersion() == null || request.modelVersion().isBlank()) {
            throw new IllegalArgumentException("modelName and modelVersion are required");
        }
        if (request.dimension() <= 0) {
            throw new IllegalArgumentException("dimension must be positive");
        }
        modelRegistry.switchActiveModel(
                request.modelName().trim(), request.modelVersion().trim(), request.dimension());
        ModelVersionRegistry.ModelInfo active = modelRegistry.getActiveModel();
        return ResponseEntity.ok(Map.of(
                "modelName", active.modelName(),
                "modelVersion", active.modelVersion(),
                "fullVersion", active.getFullVersion(),
                "dimension", active.dimension(),
                "reindexTriggered", true
        ));
    }

    /**
     * Health check endpoint.
     */
    @GetMapping("/health")
    public ResponseEntity<String> health() {
        return ResponseEntity.ok("OK");
    }

    public record SwitchModelRequest(String modelName, String modelVersion, int dimension) {
    }
}
