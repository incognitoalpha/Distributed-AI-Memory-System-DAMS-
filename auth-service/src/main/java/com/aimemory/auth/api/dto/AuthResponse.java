package com.aimemory.auth.api.dto;

import java.time.Instant;

public record AuthResponse(
        String accessToken,
        String refreshToken,
        String tokenType,
        long expiresIn,
        Instant issuedAt,
        UserResponse user,
        TenantResponse tenant
) {
}
