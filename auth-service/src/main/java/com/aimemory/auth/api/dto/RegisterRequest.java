package com.aimemory.auth.api.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Self-service registration: creates a new tenant workspace and its first admin user.
 */
public record RegisterRequest(
        @NotBlank(message = "Tenant or workspace name is required")
        @Size(max = 200, message = "Tenant name must be at most 200 characters")
        String tenantName,

        @NotBlank(message = "Email is required")
        @Email(message = "A valid email is required")
        @Size(max = 320)
        String email,

        @NotBlank(message = "Password is required")
        @Size(min = 8, max = 128, message = "Password must be between 8 and 128 characters")
        String password,

        @Size(max = 200)
        String displayName
) {
}
