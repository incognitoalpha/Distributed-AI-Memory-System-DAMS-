package com.aimemory.auth.api.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Admin endpoint payload for adding a user to the caller's tenant.
 */
public record CreateUserRequest(
        @NotBlank(message = "Email is required")
        @Email(message = "A valid email is required")
        @Size(max = 320)
        String email,

        @NotBlank(message = "Password is required")
        @Size(min = 8, max = 128, message = "Password must be between 8 and 128 characters")
        String password,

        @Size(max = 200)
        String displayName,

        List<String> roles
) {
}
