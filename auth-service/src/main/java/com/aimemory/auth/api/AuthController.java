package com.aimemory.auth.api;

import com.aimemory.auth.api.dto.AuthResponse;
import com.aimemory.auth.api.dto.CreateUserRequest;
import com.aimemory.auth.api.dto.CurrentUserResponse;
import com.aimemory.auth.api.dto.LoginRequest;
import com.aimemory.auth.api.dto.LogoutRequest;
import com.aimemory.auth.api.dto.RefreshTokenRequest;
import com.aimemory.auth.api.dto.RegisterRequest;
import com.aimemory.auth.api.dto.TenantResponse;
import com.aimemory.auth.api.dto.UpdateRolesRequest;
import com.aimemory.auth.api.dto.UpdateTenantRequest;
import com.aimemory.auth.api.dto.UserResponse;
import com.aimemory.auth.security.AuthPrincipal;
import com.aimemory.auth.service.AuthService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REST controller for credential authentication, refresh-token rotation, and
 * tenant/user administration.
 *
 * @author agent
 * @since 1.0.0
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /**
     * Registers a new tenant workspace and its first admin user.
     */
    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        AuthResponse response = authService.register(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * Authenticates with email/password and returns access + refresh tokens.
     */
    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        return ResponseEntity.ok(authService.login(request));
    }

    /**
     * Rotates a persisted refresh token and returns a fresh token pair.
     */
    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        return ResponseEntity.ok(authService.refresh(request.refreshToken()));
    }

    /**
     * Revokes a refresh token (idempotent).
     */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody LogoutRequest request) {
        authService.logout(request.refreshToken());
        return ResponseEntity.noContent().build();
    }

    /**
     * Returns the authenticated user's profile and tenant.
     */
    @GetMapping("/me")
    public ResponseEntity<CurrentUserResponse> me(@AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(authService.getCurrentUser(principal));
    }

    /**
     * Revokes all refresh tokens for the current user.
     */
    @PostMapping("/logout-all")
    public ResponseEntity<Map<String, Object>> logoutAll(
            @AuthenticationPrincipal AuthPrincipal principal) {
        int revoked = authService.logoutAll(principal);
        return ResponseEntity.ok(Map.of("revokedSessions", revoked));
    }

    @GetMapping("/users")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public ResponseEntity<List<UserResponse>> listUsers(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(authService.listUsers(principal.tenantId()));
    }

    @PostMapping("/users")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public ResponseEntity<UserResponse> createUser(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody CreateUserRequest request) {
        UserResponse created = authService.createUser(principal.tenantId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/users/{userId}/roles")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public ResponseEntity<UserResponse> updateRoles(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID userId,
            @Valid @RequestBody UpdateRolesRequest request) {
        return ResponseEntity.ok(authService.updateUserRoles(
                principal.userId(), principal.tenantId(), userId, request));
    }

    @DeleteMapping("/users/{userId}")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public ResponseEntity<Void> deactivateUser(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable UUID userId) {
        authService.deactivateUser(principal.userId(), principal.tenantId(), userId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/tenant")
    public ResponseEntity<TenantResponse> getTenant(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(authService.getTenant(principal.tenantId()));
    }

    @PutMapping("/tenant")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public ResponseEntity<TenantResponse> updateTenant(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody UpdateTenantRequest request) {
        log.debug("Updating tenant {} for admin userId={}", principal.tenantId(), principal.userId());
        return ResponseEntity.ok(authService.updateTenant(principal.tenantId(), request));
    }

    /**
     * Health check endpoint.
     */
    @GetMapping("/health")
    public ResponseEntity<String> health() {
        return ResponseEntity.ok("OK");
    }
}
