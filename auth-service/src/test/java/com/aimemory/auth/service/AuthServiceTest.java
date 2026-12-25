package com.aimemory.auth.service;

import com.aimemory.auth.api.dto.AuthResponse;
import com.aimemory.auth.api.dto.CreateUserRequest;
import com.aimemory.auth.api.dto.CurrentUserResponse;
import com.aimemory.auth.api.dto.LoginRequest;
import com.aimemory.auth.api.dto.RegisterRequest;
import com.aimemory.auth.api.dto.TenantResponse;
import com.aimemory.auth.api.dto.UpdateRolesRequest;
import com.aimemory.auth.api.dto.UpdateTenantRequest;
import com.aimemory.auth.api.dto.UserResponse;
import com.aimemory.auth.domain.RefreshToken;
import com.aimemory.auth.domain.Tenant;
import com.aimemory.auth.domain.User;
import com.aimemory.auth.repository.RefreshTokenRepository;
import com.aimemory.auth.repository.TenantRepository;
import com.aimemory.auth.repository.UserRepository;
import com.aimemory.auth.security.AuthPrincipal;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final String SECRET = "this-is-a-32-character-secret-key!!";

    @Mock
    private TenantRepository tenantRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    private PasswordEncoder passwordEncoder;
    private TokenService tokenService;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder(4); // low cost for fast tests
        tokenService = new TokenService(SECRET, 3600);
        authService = new AuthService(tenantRepository, userRepository, refreshTokenRepository,
                tokenService, passwordEncoder, 2_592_000L);

        lenient().when(tenantRepository.save(any(Tenant.class))).thenAnswer(invocation -> {
            Tenant tenant = invocation.getArgument(0);
            if (tenant.getTenantId() == null) {
                tenant.setTenantId(UUID.randomUUID());
            }
            return tenant;
        });
        lenient().when(userRepository.save(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            if (user.getUserId() == null) {
                user.setUserId(UUID.randomUUID());
            }
            return user;
        });
        lenient().when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(invocation -> {
            RefreshToken token = invocation.getArgument(0);
            if (token.getTokenId() == null) {
                token.setTokenId(UUID.randomUUID());
            }
            return token;
        });
    }

    // ---------- registration ----------

    @Test
    void register_creates_tenant_admin_user_hashes_password_and_persists_hashed_refresh_token() {
        when(userRepository.existsByEmailIgnoreCase("ada@example.com")).thenReturn(false);
        when(tenantRepository.existsBySlug(anyString())).thenReturn(false);

        AuthResponse response = authService.register(
                new RegisterRequest("  Acme Labs  ", "Ada@Example.com", "s3cret-pass", "Ada"));

        assertNotNull(response.accessToken());
        assertNotNull(response.refreshToken());
        assertEquals("Bearer", response.tokenType());
        assertEquals(3600, response.expiresIn());
        assertEquals("ada@example.com", response.user().email());
        assertEquals("Ada", response.user().displayName());
        assertTrue(response.user().active());
        assertTrue(response.user().roles().contains("ROLE_USER"));
        assertTrue(response.user().roles().contains("ROLE_ADMIN"));
        assertEquals("Acme Labs", response.tenant().name());
        assertEquals("acme-labs", response.tenant().slug());

        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(userCaptor.capture());
        User savedUser = userCaptor.getValue();
        assertNotEquals("s3cret-pass", savedUser.getPasswordHash());
        assertTrue(passwordEncoder.matches("s3cret-pass", savedUser.getPasswordHash()));

        ArgumentCaptor<RefreshToken> tokenCaptor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(tokenCaptor.capture());
        RefreshToken savedToken = tokenCaptor.getValue();
        assertNotEquals(response.refreshToken(), savedToken.getTokenHash());
        assertEquals(sha256(response.refreshToken()), savedToken.getTokenHash());
        assertTrue(savedToken.getExpiresAt().isAfter(Instant.now()));
        assertFalse(savedToken.isRevoked());

        Claims claims = tokenService.validateToken(response.accessToken());
        assertEquals(response.user().userId().toString(), claims.getSubject());
        assertEquals(response.tenant().tenantId().toString(), claims.get("tenantId", String.class));
    }

    @Test
    void register_rejects_duplicate_email_with_conflict() {
        when(userRepository.existsByEmailIgnoreCase("ada@example.com")).thenReturn(true);

        AuthException error = assertThrows(AuthException.class, () -> authService.register(
                new RegisterRequest("Acme", "ada@example.com", "s3cret-pass", null)));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals("EMAIL_ALREADY_EXISTS", error.getErrorCode());
        verify(tenantRepository, never()).save(any());
    }

    @Test
    void register_generates_unique_slug_when_base_slug_exists() {
        when(userRepository.existsByEmailIgnoreCase("ada@example.com")).thenReturn(false);
        when(tenantRepository.existsBySlug("acme-labs")).thenReturn(true);
        when(tenantRepository.existsBySlug(argThat(slug -> !"acme-labs".equals(slug)))).thenReturn(false);

        AuthResponse response = authService.register(
                new RegisterRequest("Acme Labs", "ada@example.com", "s3cret-pass", null));

        assertTrue(response.tenant().slug().startsWith("acme-labs-"));
        assertEquals("ada", response.user().displayName());
    }

    // ---------- login ----------

    @Test
    void login_with_valid_credentials_issues_tokens() {
        Tenant tenant = tenant(UUID.randomUUID(), "Acme Labs", "acme-labs");
        User user = user(tenant.getTenantId(), "ada@example.com", "s3cret-pass", List.of("ROLE_USER"));
        when(userRepository.findByEmailIgnoreCase("ada@example.com")).thenReturn(Optional.of(user));
        when(tenantRepository.findById(tenant.getTenantId())).thenReturn(Optional.of(tenant));

        AuthResponse response = authService.login(new LoginRequest("ADA@example.com", "s3cret-pass"));

        assertNotNull(response.accessToken());
        assertNotNull(response.refreshToken());
        assertEquals(user.getUserId(), response.user().userId());
        assertEquals(tenant.getTenantId(), response.tenant().tenantId());
        verify(refreshTokenRepository).save(any(RefreshToken.class));
    }

    @Test
    void login_with_wrong_password_is_unauthorized() {
        Tenant tenant = tenant(UUID.randomUUID(), "Acme", "acme");
        User user = user(tenant.getTenantId(), "ada@example.com", "s3cret-pass", List.of("ROLE_USER"));
        when(userRepository.findByEmailIgnoreCase("ada@example.com")).thenReturn(Optional.of(user));

        AuthException error = assertThrows(AuthException.class,
                () -> authService.login(new LoginRequest("ada@example.com", "wrong-pass")));

        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatus());
        assertEquals("INVALID_CREDENTIALS", error.getErrorCode());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void login_with_unknown_email_is_unauthorized() {
        when(userRepository.findByEmailIgnoreCase("nobody@example.com")).thenReturn(Optional.empty());

        AuthException error = assertThrows(AuthException.class,
                () -> authService.login(new LoginRequest("nobody@example.com", "whatever")));

        assertEquals("INVALID_CREDENTIALS", error.getErrorCode());
        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatus());
    }

    @Test
    void login_with_inactive_user_is_unauthorized() {
        Tenant tenant = tenant(UUID.randomUUID(), "Acme", "acme");
        User user = user(tenant.getTenantId(), "ada@example.com", "s3cret-pass", List.of("ROLE_USER"));
        user.setActive(false);
        when(userRepository.findByEmailIgnoreCase("ada@example.com")).thenReturn(Optional.of(user));

        AuthException error = assertThrows(AuthException.class,
                () -> authService.login(new LoginRequest("ada@example.com", "s3cret-pass")));

        assertEquals("INVALID_CREDENTIALS", error.getErrorCode());
    }

    // ---------- refresh token rotation ----------

    @Test
    void refresh_rotates_token_and_revokes_the_previous_one() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String rawToken = "old-refresh-token";
        RefreshToken existing = new RefreshToken(userId, tenantId, sha256(rawToken),
                Instant.now().plusSeconds(3600));
        existing.setTokenId(UUID.randomUUID());
        Tenant tenant = tenant(tenantId, "Acme", "acme");
        User user = new User(tenantId, "ada@example.com", "hash", "Ada", List.of("ROLE_USER"));
        user.setUserId(userId);
        user.setActive(true);

        when(refreshTokenRepository.findByTokenHash(sha256(rawToken))).thenReturn(Optional.of(existing));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(tenant));

        AuthResponse response = authService.refresh(rawToken);

        assertNotNull(response.accessToken());
        assertNotNull(response.refreshToken());
        assertNotEquals(rawToken, response.refreshToken());
        assertTrue(existing.isRevoked());
        assertNotNull(existing.getRevokedAt());
        assertNotNull(existing.getReplacedBy());

        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository, atLeast(2)).save(captor.capture());
        boolean foundNew = captor.getAllValues().stream()
                .anyMatch(t -> !t.isRevoked()
                        && sha256(response.refreshToken()).equals(t.getTokenHash()));
        assertTrue(foundNew, "New rotated refresh token should be persisted hashed");
    }

    @Test
    void refresh_reuse_revokes_all_sessions_and_throws() {
        UUID userId = UUID.randomUUID();
        String rawToken = "used-token";
        RefreshToken existing = new RefreshToken(userId, UUID.randomUUID(), sha256(rawToken),
                Instant.now().plusSeconds(3600));
        existing.setRevoked(true);
        when(refreshTokenRepository.findByTokenHash(sha256(rawToken))).thenReturn(Optional.of(existing));

        AuthException error = assertThrows(AuthException.class, () -> authService.refresh(rawToken));

        assertEquals("REFRESH_TOKEN_REUSED", error.getErrorCode());
        assertEquals(HttpStatus.UNAUTHORIZED, error.getStatus());
        verify(refreshTokenRepository).revokeAllForUser(eq(userId), any(Instant.class));
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refresh_rejects_unknown_and_expired_tokens() {
        when(refreshTokenRepository.findByTokenHash(sha256("unknown"))).thenReturn(Optional.empty());
        AuthException missing = assertThrows(AuthException.class, () -> authService.refresh("unknown"));
        assertEquals("INVALID_REFRESH_TOKEN", missing.getErrorCode());

        String expiredRaw = "expired";
        RefreshToken expired = new RefreshToken(UUID.randomUUID(), UUID.randomUUID(),
                sha256(expiredRaw), Instant.now().minusSeconds(10));
        when(refreshTokenRepository.findByTokenHash(sha256(expiredRaw))).thenReturn(Optional.of(expired));
        AuthException expiredError = assertThrows(AuthException.class,
                () -> authService.refresh(expiredRaw));
        assertEquals("REFRESH_TOKEN_EXPIRED", expiredError.getErrorCode());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refresh_rejects_disabled_user() {
        UUID userId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();
        String rawToken = "token";
        RefreshToken existing = new RefreshToken(userId, tenantId, sha256(rawToken),
                Instant.now().plusSeconds(3600));
        User user = new User(tenantId, "ada@example.com", "hash", "Ada", List.of("ROLE_USER"));
        user.setUserId(userId);
        user.setActive(false);
        when(refreshTokenRepository.findByTokenHash(sha256(rawToken))).thenReturn(Optional.of(existing));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        AuthException error = assertThrows(AuthException.class, () -> authService.refresh(rawToken));

        assertEquals("ACCOUNT_DISABLED", error.getErrorCode());
        verify(refreshTokenRepository, never()).save(any());
    }

    // ---------- logout ----------

    @Test
    void logout_revokes_matching_token_and_is_idempotent() {
        String rawToken = "logout-token";
        RefreshToken token = new RefreshToken(UUID.randomUUID(), UUID.randomUUID(),
                sha256(rawToken), Instant.now().plusSeconds(3600));
        when(refreshTokenRepository.findByTokenHash(sha256(rawToken))).thenReturn(Optional.of(token));

        authService.logout(rawToken);

        assertTrue(token.isRevoked());
        assertNotNull(token.getRevokedAt());
        verify(refreshTokenRepository).save(token);

        reset(refreshTokenRepository);
        token.setRevoked(true);
        when(refreshTokenRepository.findByTokenHash(sha256(rawToken))).thenReturn(Optional.of(token));
        authService.logout(rawToken);
        verify(refreshTokenRepository, never()).save(any());
        verify(refreshTokenRepository).findByTokenHash(sha256(rawToken));

        authService.logout(" ");
        verifyNoMoreInteractions(refreshTokenRepository);
    }

    @Test
    void logout_all_revokes_all_refresh_tokens_for_principal() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        User user = new User(tenantId, "ada@example.com", "hash", "Ada", List.of("ROLE_USER"));
        user.setUserId(userId);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(refreshTokenRepository.revokeAllForUser(eq(userId), any(Instant.class))).thenReturn(3);

        int revoked = authService.logoutAll(new AuthPrincipal(userId, tenantId, List.of("ROLE_USER")));

        assertEquals(3, revoked);
    }

    @Test
    void logout_all_rejects_cross_tenant_principal_user_mismatch() {
        UUID userId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();
        User user = new User(UUID.randomUUID(), "ada@example.com", "hash", "Ada", List.of("ROLE_USER"));
        user.setUserId(userId);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        AuthException error = assertThrows(AuthException.class,
                () -> authService.logoutAll(new AuthPrincipal(userId, tenantId, List.of("ROLE_USER"))));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        verify(refreshTokenRepository, never()).revokeAllForUser(any(), any());
    }

    // ---------- current user / admin ----------

    @Test
    void get_current_user_returns_profile_with_tenant() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Tenant tenant = tenant(tenantId, "Acme", "acme");
        User user = new User(tenantId, "ada@example.com", "hash", "Ada", List.of("ROLE_USER"));
        user.setUserId(userId);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(tenant));

        CurrentUserResponse response = authService.getCurrentUser(
                new AuthPrincipal(userId, tenantId, List.of("ROLE_USER")));

        assertEquals(userId, response.userId());
        assertEquals(tenantId, response.tenantId());
        assertEquals("Acme", response.tenant().name());
    }

    @Test
    void create_user_normalizes_roles_and_rejects_duplicates_or_unknown_roles() {
        UUID tenantId = UUID.randomUUID();
        Tenant tenant = tenant(tenantId, "Acme", "acme");
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(tenant));
        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(false);

        UserResponse created = authService.createUser(tenantId,
                new CreateUserRequest("New@Example.com", "s3cret-pass", "Newbie",
                        List.of("role_agent", " ROLE_USER ", "role_agent")));

        assertEquals("new@example.com", created.email());
        assertEquals(List.of("ROLE_AGENT", "ROLE_USER"), created.roles());
        assertTrue(created.active());

        AuthException badRole = assertThrows(AuthException.class, () -> authService.createUser(
                tenantId, new CreateUserRequest("other@example.com", "s3cret-pass", null,
                        List.of("ROLE_ROOT"))));
        assertEquals(HttpStatus.BAD_REQUEST, badRole.getStatus());

        when(userRepository.existsByEmailIgnoreCase("new@example.com")).thenReturn(true);
        AuthException duplicate = assertThrows(AuthException.class, () -> authService.createUser(
                tenantId, new CreateUserRequest("new@example.com", "s3cret-pass", null, null)));
        assertEquals("EMAIL_ALREADY_EXISTS", duplicate.getErrorCode());
    }

    @Test
    void update_user_roles_prevents_self_demotion_and_respects_tenant_isolation() {
        UUID tenantId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        User admin = new User(tenantId, "admin@example.com", "hash", "Admin",
                List.of("ROLE_ADMIN", "ROLE_USER"));
        admin.setUserId(adminId);
        when(userRepository.findById(adminId)).thenReturn(Optional.of(admin));

        AuthException selfDemote = assertThrows(AuthException.class,
                () -> authService.updateUserRoles(adminId, tenantId, adminId,
                        new UpdateRolesRequest(List.of("ROLE_USER"))));
        assertEquals(HttpStatus.BAD_REQUEST, selfDemote.getStatus());

        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        UserResponse updated = authService.updateUserRoles(adminId, tenantId, adminId,
                new UpdateRolesRequest(List.of("ROLE_ADMIN", "ROLE_AGENT")));
        assertTrue(updated.roles().contains("ROLE_AGENT"));

        UUID foreignUserId = UUID.randomUUID();
        User foreign = new User(UUID.randomUUID(), "foreign@example.com", "hash", "Foreign",
                List.of("ROLE_USER"));
        foreign.setUserId(foreignUserId);
        when(userRepository.findById(foreignUserId)).thenReturn(Optional.of(foreign));
        AuthException crossTenant = assertThrows(AuthException.class,
                () -> authService.updateUserRoles(adminId, tenantId, foreignUserId,
                        new UpdateRolesRequest(List.of("ROLE_ADMIN"))));
        assertEquals(HttpStatus.NOT_FOUND, crossTenant.getStatus());
    }

    @Test
    void deactivate_user_checks_self_cross_tenant_and_revokes_sessions() {
        UUID tenantId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        AuthException self = assertThrows(AuthException.class,
                () -> authService.deactivateUser(adminId, tenantId, adminId));
        assertEquals(HttpStatus.BAD_REQUEST, self.getStatus());

        User target = new User(tenantId, "target@example.com", "hash", "Target", List.of("ROLE_USER"));
        target.setUserId(targetId);
        when(userRepository.findById(targetId)).thenReturn(Optional.of(target));

        authService.deactivateUser(adminId, tenantId, targetId);

        assertFalse(target.isActive());
        verify(userRepository).save(target);
        verify(refreshTokenRepository).revokeAllForUser(eq(targetId), any(Instant.class));
    }

    @Test
    void tenant_lookup_and_update_trim_and_validate_existence() {
        UUID tenantId = UUID.randomUUID();
        Tenant tenant = tenant(tenantId, "Old Name", "old-name");
        when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(tenant));
        when(tenantRepository.save(any(Tenant.class))).thenReturn(tenant);

        TenantResponse updated = authService.updateTenant(tenantId, new UpdateTenantRequest("  New Name "));
        assertEquals("New Name", updated.name());
        assertEquals("New Name", authService.getTenant(tenantId).name());

        UUID missing = UUID.randomUUID();
        when(tenantRepository.findById(missing)).thenReturn(Optional.empty());
        AuthException error = assertThrows(AuthException.class, () -> authService.getTenant(missing));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
    }

    // ---------- helpers ----------

    private static Tenant tenant(UUID tenantId, String name, String slug) {
        Tenant tenant = new Tenant(name, slug);
        tenant.setTenantId(tenantId);
        return tenant;
    }

    private User user(UUID tenantId, String email, String rawPassword, List<String> roles) {
        User user = new User(tenantId, email, passwordEncoder.encode(rawPassword), "Ada", roles);
        user.setUserId(UUID.randomUUID());
        user.setActive(true);
        return user;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
