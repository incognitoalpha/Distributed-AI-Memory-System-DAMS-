package com.aimemory.ranking;

import com.aimemory.shared.time.TimeZoneDefaults;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ranking Engine - scores memory importance using heuristic model.
 *
 * @author agent
 * @since 1.0.0
 */
@SpringBootApplication(scanBasePackages = "com.aimemory")
public class RankingEngineApplication {

    public static void main(String[] args) {
        TimeZoneDefaults.useUtc();
        SpringApplication.run(RankingEngineApplication.class, args);
    }
}