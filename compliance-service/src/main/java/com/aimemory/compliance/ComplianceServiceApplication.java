package com.aimemory.compliance;

import com.aimemory.shared.time.TimeZoneDefaults;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Compliance Service - handles GDPR erasure and audit logging.
 *
 * @author agent
 * @since 1.0.0
 */
@SpringBootApplication(scanBasePackages = "com.aimemory")
public class ComplianceServiceApplication {

    public static void main(String[] args) {
        TimeZoneDefaults.useUtc();
        SpringApplication.run(ComplianceServiceApplication.class, args);
    }
}