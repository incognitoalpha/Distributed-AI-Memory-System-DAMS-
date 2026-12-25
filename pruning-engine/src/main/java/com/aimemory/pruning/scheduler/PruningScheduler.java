package com.aimemory.pruning.scheduler;

import com.aimemory.pruning.service.PruningExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Scheduled job that runs daily to prune low-value memories and to hard-delete
 * memories whose retention hold has expired. Delegates to
 * {@link PruningExecutionService}, which is also callable via the REST API.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class PruningScheduler {

    private static final Logger log = LoggerFactory.getLogger(PruningScheduler.class);

    private final PruningExecutionService executionService;

    public PruningScheduler(PruningExecutionService executionService) {
        this.executionService = executionService;
    }

    /**
     * Daily pruning job - runs at 02:00 UTC.
     */
    @Scheduled(cron = "0 0 2 * * ?", zone = "UTC")
    public void runPruningJob() {
        log.info("Starting daily pruning job at {}", Instant.now());
        try {
            PruningExecutionService.PruneRunResult result = executionService.runPruning(null);
            log.info("Pruning job complete: tenants={}, candidates={}, pruned={}",
                    result.tenantsProcessed(), result.candidates(), result.pruned());
        } catch (Exception e) {
            log.error("Pruning job failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Hard-delete job - runs daily to permanently delete memories
     * whose hard-delete-eligible-at has passed.
     */
    @Scheduled(cron = "0 0 3 * * ?", zone = "UTC")
    public void runHardDeleteJob() {
        log.info("Starting hard-delete job at {}", Instant.now());
        try {
            PruningExecutionService.HardDeleteResult result = executionService.runHardDelete();
            log.info("Hard-delete job complete: {} memories permanently deleted", result.deleted());
        } catch (Exception e) {
            log.error("Hard-delete job failed: {}", e.getMessage(), e);
        }
    }
}
