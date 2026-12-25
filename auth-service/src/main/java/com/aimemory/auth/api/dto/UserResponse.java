package com.aimemory.auth.api.dto;

import com.aimemory.auth.domain.User;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record UserResponse(
        UUID userId,
        UUID tenantId,
        String email,
        String displayName,
        List<String> roles,
        boolean active,
        Instant createdAt
) {
    public static UserResponse from(User user) {
        return new UserResponse(
                user.getUserId(),
                user.getTenantId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getRoleList(),
                user.isActive(),
                user.getCreatedAt()
        );
    }
}
