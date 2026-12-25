package com.aimemory.embedding.kafka;

import com.aimemory.embedding.reindex.ReindexJobLauncher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Consumes reindex.triggered events (published when the active embedding model changes)
 * and launches the batch reindex job.
 */
@Component
public class ReindexTriggeredConsumer {

    private static final Logger log = LoggerFactory.getLogger(ReindexTriggeredConsumer.class);

    private final ReindexJobLauncher reindexJobLauncher;

    public ReindexTriggeredConsumer(ReindexJobLauncher reindexJobLauncher) {
        this.reindexJobLauncher = reindexJobLauncher;
    }

    @KafkaListener(topics = "reindex.triggered", groupId = "embedding-service-reindex")
    public void handleReindexTriggered(Map<String, Object> event) {
        log.info("Received reindex.triggered event: oldModelVersion={} newModelVersion={}",
                event.get("oldModelVersion"), event.get("newModelVersion"));
        try {
            ReindexJobLauncher.ReindexJobStatus status = reindexJobLauncher.runReindex();
            log.info("Triggered reindex job executionId={} status={} read={} reindexed={}",
                    status.executionId(), status.status(),
                    status.memoriesRead(), status.memoriesReindexed());
        } catch (Exception e) {
            log.error("Reindex job triggered by event failed: {}", e.getMessage(), e);
        }
    }
}
