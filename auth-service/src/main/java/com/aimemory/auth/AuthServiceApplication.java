package com.aimemory.auth;

import com.aimemory.shared.time.TimeZoneDefaults;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Auth Service - handles credential authentication, JWT issuance/validation,
 * refresh-token rotation, and tenant/user management.
 *
 * @author agent
 * @since 1.0.0
 */
@SpringBootApplication
public class AuthServiceApplication {

    public static void main(String[] args) {
        TimeZoneDefaults.useUtc();
        SpringApplication.run(AuthServiceApplication.class, args);
    }
}
