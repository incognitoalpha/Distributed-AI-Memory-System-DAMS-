package com.aimemory.auth.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Service for JWT token issuance and validation.
 *
 * <p>Supports signing-key rotation: tokens are signed with the configured current
 * {@code jwt.secret} and tagged with {@code jwt.key-id}; validation accepts the current
 * key plus any comma-separated secrets in {@code jwt.previous-secrets}.</p>
 *
 * @author agent
 * @since 1.0.0
 */
@Service
public class TokenService {

    private static final Logger log = LoggerFactory.getLogger(TokenService.class);

    /** Expired tokens may still be refreshed for up to 7 days after expiry. */
    private static final long REFRESH_GRACE_SECONDS = 7L * 24 * 60 * 60;

    private final SecretKey secretKey;
    private final List<SecretKey> verificationKeys;
    private final String keyId;
    private final long jwtExpirySeconds;

    /**
     * Backwards-compatible constructor (no key rotation) used by unit tests.
     */
    public TokenService(String jwtSecret, long jwtExpirySeconds) {
        this(jwtSecret, jwtExpirySeconds, "v1", "");
    }

    @Autowired
    public TokenService(
            @Value("${jwt.secret}") String jwtSecret,
            @Value("${jwt.expiry-seconds:3600}") long jwtExpirySeconds,
            @Value("${jwt.key-id:v1}") String keyId,
            @Value("${jwt.previous-secrets:}") String previousSecrets) {
        this.secretKey = Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
        this.verificationKeys = new ArrayList<>();
        this.verificationKeys.add(this.secretKey);
        if (previousSecrets != null && !previousSecrets.isBlank()) {
            for (String previous : previousSecrets.split(",")) {
                String candidate = previous.trim();
                if (candidate.isEmpty()) {
                    continue;
                }
                try {
                    this.verificationKeys.add(
                            Keys.hmacShaKeyFor(candidate.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    log.warn("Ignoring invalid jwt.previous-secrets entry: {}", e.getMessage());
                }
            }
        }
        this.keyId = (keyId == null || keyId.isBlank()) ? "v1" : keyId;
        this.jwtExpirySeconds = jwtExpirySeconds;
    }

    /**
     * Generates a JWT token for the given tenant and user.
     *
     * @param tenantId the tenant ID
     * @param userId   the user ID
     * @param roles    the user's roles
     * @return the JWT token string
     */
    public String generateToken(UUID tenantId, UUID userId, List<String> roles) {
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(jwtExpirySeconds);

        return Jwts.builder()
                .header().keyId(keyId).and()
                .id(UUID.randomUUID().toString())
                .subject(userId.toString())
                .claim("tenantId", tenantId.toString())
                .claim("roles", roles != null ? roles : List.of("ROLE_USER"))
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .issuer("auth-service")
                .signWith(secretKey)
                .compact();
    }

    /**
     * Validates a JWT token and extracts claims. Tries the current key first and
     * then any previous keys configured for rotation.
     *
     * @param token the JWT token to validate
     * @return the token claims if valid
     * @throws JwtException if token is invalid or expired
     */
    public Claims validateToken(String token) {
        JwtException lastFailure = null;
        for (SecretKey candidate : verificationKeys) {
            try {
                return Jwts.parser()
                        .verifyWith(candidate)
                        .build()
                        .parseSignedClaims(token)
                        .getPayload();
            } catch (ExpiredJwtException e) {
                // Signature verified against this key; token really is expired.
                log.warn("JWT validation failed: {}", e.getMessage());
                throw e;
            } catch (JwtException e) {
                lastFailure = e;
            }
        }
        if (lastFailure != null) {
            log.warn("JWT validation failed: {}", lastFailure.getMessage());
            throw lastFailure;
        }
        throw new JwtException("No verification key available");
    }

    /**
     * Extracts tenant ID from token claims.
     */
    public UUID extractTenantId(Claims claims) {
        String tenantId = claims.get("tenantId", String.class);
        return UUID.fromString(tenantId);
    }

    /**
     * Extracts user ID from token subject.
     */
    public UUID extractUserId(Claims claims) {
        return UUID.fromString(claims.getSubject());
    }

    /**
     * Extracts roles from token claims.
     */
    @SuppressWarnings("unchecked")
    public List<String> extractRoles(Claims claims) {
        List<String> roles = claims.get("roles", List.class);
        return roles != null ? roles : List.of();
    }

    /**
     * Checks if a token is expired.
     */
    public boolean isTokenExpired(Claims claims) {
        Date expiration = claims.getExpiration();
        return expiration == null || expiration.before(Date.from(Instant.now()));
    }

    /**
     * Legacy helper that refreshes an existing JWT, returning a new token with the same
     * claims. Tokens expired within the refresh grace period are accepted as long as
     * their signature is valid. New login/refresh flows use persisted, rotating refresh
     * tokens in {@link AuthService}.
     *
     * @param token the existing token
     * @return a new token with extended expiry
     */
    public String refreshToken(String token) {
        Claims claims;
        try {
            claims = validateToken(token);
        } catch (ExpiredJwtException e) {
            // Signature was already verified before the expiry check failed.
            claims = e.getClaims();
            Date expiration = claims.getExpiration();
            if (expiration == null
                    || expiration.toInstant().plusSeconds(REFRESH_GRACE_SECONDS)
                    .isBefore(Instant.now())) {
                throw e;
            }
            log.info("Refreshing expired token within grace period");
        }
        UUID tenantId = extractTenantId(claims);
        UUID userId = extractUserId(claims);
        List<String> roles = extractRoles(claims);

        log.info("Refreshing token for userId={}", userId);
        return generateToken(tenantId, userId, roles);
    }

    public long getJwtExpirySeconds() {
        return jwtExpirySeconds;
    }

    public String getKeyId() {
        return keyId;
    }
}
