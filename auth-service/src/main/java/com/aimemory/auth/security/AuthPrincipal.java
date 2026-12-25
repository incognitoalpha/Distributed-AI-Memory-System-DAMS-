package com.aimemory.auth.security;

import java.util.List;
import java.util.UUID;

/**
 * Authenticated principal populated from a validated JWT and the current user record.
 */
public record AuthPrincipal(UUID userId, UUID tenantId, List<String> roles) {
    public boolean hasRole(String role) {
        return roles != null && roles.contains(role);
    }
}
