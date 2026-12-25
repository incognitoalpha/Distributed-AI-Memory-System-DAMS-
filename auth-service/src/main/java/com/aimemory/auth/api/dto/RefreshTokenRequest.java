package com.aimemory.auth.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Request DTO for rotating a persisted refresh token.
 */
public record RefreshTokenRequest(
        @NotBlank(message = "Refresh token is required")
        String refreshToken
) {
}
