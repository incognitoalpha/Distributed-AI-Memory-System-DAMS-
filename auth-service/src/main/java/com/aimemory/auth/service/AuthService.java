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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Real credential-based authentication and tenant/user management.
 * Passwords are stored as BCrypt hashes; refresh tokens are opaque, hashed at rest,
 * rotated on use, and revoked on logout/deactivation.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private static final Set<String> ALLOWED_ROLES =
            Set.of("ROLE_USER", "ROLE_ADMIN", "ROLE_AGENT");

    private final TenantRepository tenantRepository;
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TokenService tokenService;
    private final PasswordEncoder passwordEncoder;
    private final SecureRandom secureRandom = new SecureRandom();
    private final long refreshExpirySeconds;

    public AuthService(
            TenantRepository tenantRepository,
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            TokenService tokenService,
            PasswordEncoder passwordEncoder,
            @Value("${jwt.refresh-expiry-seconds:2592000}") long refreshExpirySeconds) {
        this.tenantRepository = tenantRepository;
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.tokenService = tokenService;
        this.passwordEncoder = passwordEncoder;
        this.refreshExpirySeconds = refreshExpirySeconds > 0 ? refreshExpirySeconds : 2_592_000L;
    }

    /**
     * Self-service registration: creates a tenant workspace and its first admin user.
     */
    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String email = normalizeEmail(request.email());
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw AuthException.conflict("EMAIL_ALREADY_EXISTS",
                    "An account with this email already exists");
        }

        Tenant tenant = new Tenant(request.tenantName().trim(), uniqueSlug(request.tenantName()));
        tenant = tenantRepository.save(tenant);

        User user = new User(
                tenant.getTenantId(),
                email,
                passwordEncoder.encode(request.password()),
                displayNameOrDefault(request.displayName(), email),
                List.of("ROLE_USER", "ROLE_ADMIN"));
        user.setActive(true);
        user = userRepository.save(user);

        log.info("Registered tenantId={} userId={}", tenant.getTenantId(), user.getUserId());
        return issueTokens(user, tenant);
    }

    /**
     * Verifies email/password credentials and issues access + refresh tokens.
     */
    @Transactional
    public AuthResponse login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        User user = userRepository.findByEmailIgnoreCase(email).orElse(null);
        if (user == null) {
            // Perform a hash comparison even for unknown emails to avoid a timing oracle.
            passwordEncoder.matches(request.password(), "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy");
            throw AuthException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }
        if (!user.isActive() || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw AuthException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }
        Tenant tenant = tenantRepository.findById(user.getTenantId())
                .orElseThrow(() -> AuthException.unauthorized("INVALID_TENANT", "Account tenant not found"));

        log.info("Login succeeded userId={} tenantId={}", user.getUserId(), tenant.getTenantId());
        return issueTokens(user, tenant);
    }

    /**
     * Rotates a persisted refresh token. Reuse of an already-revoked token revokes all
     * active sessions for that user.
     */
    @Transactional(noRollbackFor = AuthException.class)
    public AuthResponse refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw AuthException.unauthorized("INVALID_REFRESH_TOKEN", "Refresh token is required");
        }
        String hash = hashToken(rawRefreshToken.trim());
        RefreshToken existing = refreshTokenRepository.findByTokenHash(hash)
                .orElseThrow(() -> AuthException.unauthorized(
                        "INVALID_REFRESH_TOKEN", "Refresh token is invalid or expired"));

        Instant now = Instant.now();
        if (existing.isRevoked()) {
            log.warn("Refresh token reuse detected for userId={}; revoking all sessions",
                    existing.getUserId());
            refreshTokenRepository.revokeAllForUser(existing.getUserId(), now);
            throw AuthException.unauthorized("REFRESH_TOKEN_REUSED",
                    "Refresh token has already been used; please sign in again");
        }
        if (!existing.getExpiresAt().isAfter(now)) {
            throw AuthException.unauthorized("REFRESH_TOKEN_EXPIRED", "Refresh token has expired");
        }

        User user = userRepository.findById(existing.getUserId())
                .orElseThrow(() -> AuthException.unauthorized(
                        "INVALID_REFRESH_TOKEN", "Refresh token user no longer exists"));
        if (!user.isActive()) {
            throw AuthException.unauthorized("ACCOUNT_DISABLED", "User account is disabled");
        }
        Tenant tenant = tenantRepository.findById(user.getTenantId())
                .orElseThrow(() -> AuthException.unauthorized("INVALID_TENANT", "Account tenant not found"));

        String newRawToken = generateRefreshToken();
        RefreshToken rotated = refreshTokenRepository.save(new RefreshToken(
                user.getUserId(),
                user.getTenantId(),
                hashToken(newRawToken),
                now.plusSeconds(refreshExpirySeconds)));

        existing.setRevoked(true);
        existing.setRevokedAt(now);
        existing.setReplacedBy(rotated.getTokenId());
        refreshTokenRepository.save(existing);

        String accessToken = tokenService.generateToken(
                tenant.getTenantId(), user.getUserId(), user.getRoleList());
        return new AuthResponse(
                accessToken,
                newRawToken,
                "Bearer",
                tokenService.getJwtExpirySeconds(),
                now,
                UserResponse.from(user),
                TenantResponse.from(tenant));
    }

    /**
     * Revokes the supplied refresh token. Idempotent.
     */
    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }
        refreshTokenRepository.findByTokenHash(hashToken(rawRefreshToken.trim()))
                .ifPresent(token -> {
                    if (!token.isRevoked()) {
                        token.setRevoked(true);
                        token.setRevokedAt(Instant.now());
                        refreshTokenRepository.save(token);
                    }
                });
    }

    /**
     * Revokes all refresh tokens for the authenticated user.
     */
    @Transactional
    public int logoutAll(AuthPrincipal principal) {
        requireSameTenantUser(principal.userId(), principal.tenantId());
        return refreshTokenRepository.revokeAllForUser(principal.userId(), Instant.now());
    }

    @Transactional(readOnly = true)
    public CurrentUserResponse getCurrentUser(AuthPrincipal principal) {
        User user = requireSameTenantUser(principal.userId(), principal.tenantId());
        Tenant tenant = requireTenant(principal.tenantId());
        return CurrentUserResponse.of(UserResponse.from(user), TenantResponse.from(tenant));
    }

    @Transactional(readOnly = true)
    public List<UserResponse> listUsers(UUID tenantId) {
        requireTenant(tenantId);
        return userRepository.findByTenantIdOrderByCreatedAtAsc(tenantId).stream()
                .map(UserResponse::from)
                .toList();
    }

    @Transactional
    public UserResponse createUser(UUID tenantId, CreateUserRequest request) {
        Tenant tenant = requireTenant(tenantId);
        String email = normalizeEmail(request.email());
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw AuthException.conflict("EMAIL_ALREADY_EXISTS",
                    "An account with this email already exists");
        }
        List<String> roles = normalizeRoles(request.roles());
        User user = new User(
                tenant.getTenantId(),
                email,
                passwordEncoder.encode(request.password()),
                displayNameOrDefault(request.displayName(), email),
                roles);
        user.setActive(true);
        User saved = userRepository.save(user);
        log.info("Admin tenantId={} created userId={}", tenantId, saved.getUserId());
        return UserResponse.from(saved);
    }

    @Transactional
    public UserResponse updateUserRoles(
            UUID actorUserId,
            UUID tenantId,
            UUID targetUserId,
            UpdateRolesRequest request) {
        User target = requireSameTenantUser(targetUserId, tenantId);
        List<String> roles = normalizeRoles(request.roles());
        if (target.getUserId().equals(actorUserId) && !roles.contains("ROLE_ADMIN")) {
            throw AuthException.badRequest("You cannot remove your own ROLE_ADMIN permission");
        }
        target.setRoleList(roles);
        User saved = userRepository.save(target);
        log.info("Updated roles for userId={} tenantId={} roles={}",
                targetUserId, tenantId, saved.getRoleList());
        return UserResponse.from(saved);
    }

    @Transactional
    public void deactivateUser(UUID actorUserId, UUID tenantId, UUID targetUserId) {
        if (actorUserId.equals(targetUserId)) {
            throw AuthException.badRequest("You cannot deactivate your own account");
        }
        User target = requireSameTenantUser(targetUserId, tenantId);
        target.setActive(false);
        userRepository.save(target);
        refreshTokenRepository.revokeAllForUser(targetUserId, Instant.now());
        log.info("Deactivated userId={} tenantId={}", targetUserId, tenantId);
    }

    @Transactional(readOnly = true)
    public TenantResponse getTenant(UUID tenantId) {
        return TenantResponse.from(requireTenant(tenantId));
    }

    @Transactional
    public TenantResponse updateTenant(UUID tenantId, UpdateTenantRequest request) {
        Tenant tenant = requireTenant(tenantId);
        tenant.setName(request.name().trim());
        Tenant saved = tenantRepository.save(tenant);
        return TenantResponse.from(saved);
    }

    private AuthResponse issueTokens(User user, Tenant tenant) {
        Instant now = Instant.now();
        String rawRefreshToken = generateRefreshToken();
        refreshTokenRepository.save(new RefreshToken(
                user.getUserId(),
                tenant.getTenantId(),
                hashToken(rawRefreshToken),
                now.plusSeconds(refreshExpirySeconds)));
        String accessToken = tokenService.generateToken(
                tenant.getTenantId(), user.getUserId(), user.getRoleList());
        return new AuthResponse(
                accessToken,
                rawRefreshToken,
                "Bearer",
                tokenService.getJwtExpirySeconds(),
                now,
                UserResponse.from(user),
                TenantResponse.from(tenant));
    }

    private User requireSameTenantUser(UUID userId, UUID tenantId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> AuthException.notFound("User not found"));
        if (!user.getTenantId().equals(tenantId)) {
            // Do not reveal existence of users in other tenants.
            throw AuthException.notFound("User not found");
        }
        return user;
    }

    private Tenant requireTenant(UUID tenantId) {
        return tenantRepository.findById(tenantId)
                .orElseThrow(() -> AuthException.notFound("Tenant not found"));
    }

    private List<String> normalizeRoles(List<String> requested) {
        Set<String> roles = new LinkedHashSet<>();
        if (requested == null || requested.isEmpty()) {
            roles.add("ROLE_USER");
        } else {
            for (String role : requested) {
                if (role == null || role.isBlank()) {
                    continue;
                }
                String normalized = role.trim().toUpperCase(Locale.ROOT);
                if (!ALLOWED_ROLES.contains(normalized)) {
                    throw AuthException.badRequest("Unsupported role: " + role);
                }
                roles.add(normalized);
            }
        }
        if (roles.isEmpty()) {
            roles.add("ROLE_USER");
        }
        return new ArrayList<>(roles);
    }

    private String uniqueSlug(String tenantName) {
        String base = tenantName.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        if (base.isBlank()) {
            base = "workspace";
        }
        if (base.length() > 90) {
            base = base.substring(0, 90);
        }
        String slug = base;
        int attempts = 0;
        while (tenantRepository.existsBySlug(slug)) {
            attempts++;
            if (attempts > 10) {
                return base + "-" + UUID.randomUUID().toString().substring(0, 8);
            }
            slug = base + "-" + randomHex(3);
        }
        return slug;
    }

    private String generateRefreshToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomHex(int byteLength) {
        byte[] bytes = new byte[byteLength];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String hashToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String displayNameOrDefault(String displayName, String email) {
        if (displayName != null && !displayName.isBlank()) {
            return displayName.trim();
        }
        int at = email.indexOf('@');
        return at > 0 ? email.substring(0, at) : email;
    }
}
