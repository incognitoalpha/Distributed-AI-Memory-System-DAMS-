package com.aimemory.embedding.reindex;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Launches the reindex batch job on demand (REST trigger or reindex.triggered event).
 */
@Service
public class ReindexJobLauncher {

    private static final Logger log = LoggerFactory.getLogger(ReindexJobLauncher.class);

    private final JobLauncher jobLauncher;
    private final Job reindexJob;

    public ReindexJobLauncher(
            JobLauncher jobLauncher,
            @Qualifier("reindexJob") Job reindexJob) {
        this.jobLauncher = jobLauncher;
        this.reindexJob = reindexJob;
    }

    public ReindexJobStatus runReindex() {
        try {
            String runId = UUID.randomUUID().toString();
            JobExecution execution = jobLauncher.run(
                    reindexJob,
                    new JobParametersBuilder()
                            .addString("runId", runId)
                            .addLong("timestamp", System.currentTimeMillis())
                            .toJobParameters());
            long readCount = 0;
            long writeCount = 0;
            for (StepExecution step : execution.getStepExecutions()) {
                readCount += step.getReadCount();
                writeCount += step.getWriteCount();
            }
            log.info("Reindex job executionId={} status={} read={} written={}",
                    execution.getId(), execution.getStatus(), readCount, writeCount);
            return new ReindexJobStatus(
                    execution.getId(),
                    execution.getStatus().name(),
                    readCount,
                    writeCount,
                    execution.getExitStatus().getExitCode());
        } catch (Exception e) {
            log.error("Failed to launch reindex job: {}", e.getMessage(), e);
            throw new IllegalStateException("Failed to launch reindex job: " + e.getMessage(), e);
        }
    }

    public record ReindexJobStatus(
            Long executionId,
            String status,
            long memoriesRead,
            long memoriesReindexed,
            String exitCode
    ) {
    }
}
