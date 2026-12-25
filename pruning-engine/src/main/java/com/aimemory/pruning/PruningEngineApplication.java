package com.aimemory.pruning;

import com.aimemory.shared.time.TimeZoneDefaults;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Pruning Engine - handles memory lifecycle (soft-delete, summarization, hard-delete).
 *
 * @author agent
 * @since 1.0.0
 */
@SpringBootApplication(scanBasePackages = "com.aimemory")
@org.springframework.scheduling.annotation.EnableScheduling
public class PruningEngineApplication {

    public static void main(String[] args) {
        TimeZoneDefaults.useUtc();
        SpringApplication.run(PruningEngineApplication.class, args);
    }
}