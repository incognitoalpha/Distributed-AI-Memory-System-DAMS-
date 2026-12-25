package com.aimemory.auth.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Current authenticated user profile combined with their tenant.
 */
public record CurrentUserResponse(
        UUID userId,
        UUID tenantId,
        String email,
        String displayName,
        List<String> roles,
        boolean active,
        Instant createdAt,
        TenantResponse tenant
) {
    public static CurrentUserResponse of(UserResponse user, TenantResponse tenant) {
        return new CurrentUserResponse(
                user.userId(),
                user.tenantId(),
                user.email(),
                user.displayName(),
                user.roles(),
                user.active(),
                user.createdAt(),
                tenant
        );
    }
}
