package com.aimemory.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Global filter that validates JWT tokens on incoming requests.
 * Rejects requests with invalid or missing tokens with 401 Unauthorized.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class JwtAuthFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);
    private static final String AUTHORIZATION_HEADER = "Authorization";
    private static final String Bearer_PREFIX = "Bearer ";

    private final SecretKey secretKey;

    public JwtAuthFilter(@Value("${jwt.secret}") String jwtSecret) {
        this.secretKey = Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        // Skip validation for actuator endpoints
        String path = request.getPath().value();
        if (path.startsWith("/actuator")) {
            return chain.filter(exchange);
        }

        // Skip validation for auth endpoints (token generation)
        if (path.equals("/auth") || path.startsWith("/auth/")) {
            return chain.filter(exchange);
        }

        String authHeader = request.getHeaders().getFirst(AUTHORIZATION_HEADER);

        if (authHeader == null || !authHeader.startsWith(Bearer_PREFIX)) {
            log.warn("Missing or invalid Authorization header for path: {}", path);
            return unauthorized(exchange.getResponse(), "Missing or invalid Authorization header");
        }

        String token = authHeader.substring(Bearer_PREFIX.length());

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
        return Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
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