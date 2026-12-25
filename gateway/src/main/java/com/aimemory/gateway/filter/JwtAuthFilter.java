package com.aimemory.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Global filter that validates JWT tokens on incoming API requests.
 * Public surfaces (landing UI, API docs/OpenAPI, health checks, registration/login/
 * refresh/logout) pass through without a token. All protected endpoints require a valid
 * Bearer token signed by the current key or a configured previous key (key rotation).
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class JwtAuthFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);
    private static final String AUTHORIZATION_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    /** Auth-service endpoints that must remain reachable without an access token. */
    private static final Set<String> PUBLIC_AUTH_PATHS = Set.of(
            "/auth/register",
            "/auth/login",
            "/auth/refresh",
            "/auth/logout",
            "/auth/health"
    );

    /** Exact public paths for the product UI, docs, and health endpoints. */
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/",
            "/index.html",
            "/app.js",
            "/styles.css",
            "/favicon.ico",
            "/swagger-ui.html",
            "/openapi.yaml",
            "/api-docs"
    );

    /** Public path prefixes for static assets and embedded API docs. */
    private static final List<String> PUBLIC_PREFIXES = List.of(
            "/swagger-ui/",
            "/webjars/",
            "/assets/"
    );

    private final List<SecretKey> verificationKeys;

    /**
     * Backwards-compatible constructor used by unit tests (single signing key).
     */
    public JwtAuthFilter(String jwtSecret) {
        this(jwtSecret, "");
    }

    @Autowired
    public JwtAuthFilter(
            @Value("${jwt.secret}") String jwtSecret,
            @Value("${jwt.previous-secrets:}") String previousSecrets) {
        this.verificationKeys = new ArrayList<>();
        this.verificationKeys.add(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)));
        if (previousSecrets != null && !previousSecrets.isBlank()) {
            for (String candidate : previousSecrets.split(",")) {
                String trimmed = candidate.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    this.verificationKeys.add(Keys.hmacShaKeyFor(trimmed.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    log.warn("Ignoring invalid jwt.previous-secrets entry: {}", e.getMessage());
                }
            }
        }
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();

        // Let CORS preflight requests through; the browser cannot attach Authorization.
        if (HttpMethod.OPTIONS.equals(request.getMethod())) {
            return chain.filter(exchange);
        }

        if (isPublicPath(path)) {
            return chain.filter(exchange);
        }

        String authHeader = request.getHeaders().getFirst(AUTHORIZATION_HEADER);

        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            log.warn("Missing or invalid Authorization header for path: {}", path);
            return unauthorized(exchange.getResponse(), "Missing or invalid Authorization header");
        }

        String token = authHeader.substring(BEARER_PREFIX.length()).trim();

        try {
            Claims claims = validateToken(token);

            // Add claims to exchange attributes for downstream use
            String tenantId = claims.get("tenantId", String.class);
            String userId = claims.getSubject();
            @SuppressWarnings("unchecked")
            List<String> roles = claims.get("roles", List.class);

            UUID parsedTenantId = parseUuidClaim(tenantId);
            UUID parsedUserId = parseUuidClaim(userId);
            if (parsedTenantId == null || parsedUserId == null) {
                log.warn("JWT missing valid tenantId/userId claim for path: {}", path);
                return unauthorized(exchange.getResponse(), "Invalid token claims");
            }

            exchange.getAttributes().put("tenantId", parsedTenantId);
            exchange.getAttributes().put("userId", parsedUserId);
            exchange.getAttributes().put("roles", roles != null ? roles : List.of());

            log.debug("JWT validated for userId={} tenantId={}", userId, tenantId);

            return chain.filter(exchange);
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("JWT validation failed for path {}: {}", path, e.getMessage());
            return unauthorized(exchange.getResponse(), "Invalid or expired token");
        }
    }

    private static boolean isPublicPath(String path) {
        if (path == null) {
            return false;
        }
        if (path.startsWith("/actuator")) {
            return true;
        }
        if (PUBLIC_PATHS.contains(path)) {
            return true;
        }
        if (PUBLIC_AUTH_PATHS.contains(path)) {
            return true;
        }
        for (String prefix : PUBLIC_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static UUID parseUuidClaim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private Claims validateToken(String token) {
        JwtException lastFailure = null;
        for (SecretKey key : verificationKeys) {
            try {
                return Jwts.parser()
                        .verifyWith(key)
                        .build()
                        .parseSignedClaims(token)
                        .getPayload();
            } catch (ExpiredJwtException e) {
                // Signature matched this key; the token is genuinely expired.
                throw e;
            } catch (JwtException e) {
                lastFailure = e;
            }
        }
        throw lastFailure != null ? lastFailure : new JwtException("No verification key available");
    }

    private Mono<Void> unauthorized(ServerHttpResponse response, String message) {
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().add("Content-Type", "application/json");
        String body = String.format("{\"error\":\"UNAUTHORIZED\",\"message\":\"%s\"}", message);
        return response.writeWith(Mono.just(response.bufferFactory()
                .wrap(body.getBytes(StandardCharsets.UTF_8))));
    }

    @Override
    public int getOrder() {
        // Must run before TenantInjectionFilter so exchange attributes are populated.
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
