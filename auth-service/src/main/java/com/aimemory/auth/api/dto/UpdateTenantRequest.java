package com.aimemory.auth.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record UpdateTenantRequest(
        @NotBlank(message = "Tenant name is required")
        @Size(max = 200, message = "Tenant name must be at most 200 characters")
        String name
) {
}
