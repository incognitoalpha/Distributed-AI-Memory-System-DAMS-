package com.aimemory.gateway.filter;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JwtAuthFilterTest {

    private static final String SECRET = "this-is-a-32-character-secret-key!!";
    private static final String OLD_SECRET = "this-was-the-previous-32-char-key!!";
    private JwtAuthFilter jwtAuthFilter;
    private GatewayFilterChain mockChain;

    @BeforeEach
    void setUp() {
        jwtAuthFilter = new JwtAuthFilter(SECRET);
        mockChain = mock(GatewayFilterChain.class);
        when(mockChain.filter(any())).thenReturn(Mono.empty());
    }

    @Test
    void filter_passes_for_health_endpoint() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/actuator/health").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        verify(mockChain).filter(exchange);
    }

    @Test
    void filter_passes_for_public_auth_endpoints() {
        for (String path : List.of("/auth/login", "/auth/register", "/auth/refresh",
                "/auth/logout", "/auth/health")) {
            MockServerHttpRequest request = MockServerHttpRequest.post(path).build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            jwtAuthFilter.filter(exchange, mockChain);

            assertNull(exchange.getResponse().getStatusCode(), "Expected public path: " + path);
            verify(mockChain, atLeastOnce()).filter(exchange);
        }
    }

    @Test
    void filter_passes_for_public_ui_and_docs_assets() {
        for (String path : List.of("/", "/index.html", "/app.js", "/styles.css",
                "/openapi.yaml", "/swagger-ui.html", "/swagger-ui/index.html",
                "/webjars/swagger-ui/5.17.14/swagger-ui.css")) {
            MockServerHttpRequest request = MockServerHttpRequest.get(path).build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            jwtAuthFilter.filter(exchange, mockChain);

            assertNull(exchange.getResponse().getStatusCode(), "Expected public asset: " + path);
        }
    }

    @Test
    void filter_protects_auth_me_and_pruning() {
        for (String path : List.of("/auth/me", "/auth/users", "/auth/tenant", "/api/v1/pruning/run")) {
            MockServerHttpRequest request = MockServerHttpRequest.get(path).build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            jwtAuthFilter.filter(exchange, mockChain);

            assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode(),
                    "Expected protected path: " + path);
        }
    }

    @Test
    void filter_passes_for_options_preflight_without_token() {
        MockServerHttpRequest request = MockServerHttpRequest.options("/api/v1/memories").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        assertNull(exchange.getResponse().getStatusCode());
        verify(mockChain).filter(exchange);
    }

    @Test
    void filter_returns_401_for_missing_auth_header() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    void filter_returns_401_for_invalid_bearer_token() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories")
                .header("Authorization", "Bearer not.a.valid.jwt")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    void filter_passes_for_valid_token() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String validToken = token(SECRET, tenantId, userId, Instant.now().plus(1, ChronoUnit.HOURS));

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories")
                .header("Authorization", "Bearer " + validToken)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        // Should pass validation and call chain
        verify(mockChain).filter(exchange);
        assertEquals(tenantId, exchange.getAttribute("tenantId"));
        assertEquals(userId, exchange.getAttribute("userId"));
        assertEquals(List.of("ROLE_USER"), exchange.getAttribute("roles"));
    }

    @Test
    void filter_accepts_token_signed_with_previous_key_during_rotation() {
        JwtAuthFilter rotatingFilter = new JwtAuthFilter(SECRET, OLD_SECRET + ",another-old-secret-key-at-least-32-chars");
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String oldToken = token(OLD_SECRET, tenantId, userId, Instant.now().plus(1, ChronoUnit.HOURS));

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories")
                .header("Authorization", "Bearer " + oldToken)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        rotatingFilter.filter(exchange, mockChain);

        verify(mockChain).filter(exchange);
        assertEquals(tenantId, exchange.getAttribute("tenantId"));
    }

    @Test
    void filter_rejects_token_signed_with_unknown_key() {
        JwtAuthFilter rotatingFilter = new JwtAuthFilter(SECRET, OLD_SECRET);
        String unknownToken = token("a-completely-different-32-char-key!!", UUID.randomUUID(),
                UUID.randomUUID(), Instant.now().plus(1, ChronoUnit.HOURS));

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories")
                .header("Authorization", "Bearer " + unknownToken)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        rotatingFilter.filter(exchange, mockChain);

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    void filter_rejects_expired_token() {
        String expiredToken = token(SECRET, UUID.randomUUID(), UUID.randomUUID(),
                Instant.now().minus(1, ChronoUnit.HOURS));

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories")
                .header("Authorization", "Bearer " + expiredToken)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        jwtAuthFilter.filter(exchange, mockChain);

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    private static String token(String secret, UUID tenantId, UUID userId, Instant expiry) {
        SecretKey key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder()
                .subject(userId.toString())
                .claim("tenantId", tenantId.toString())
                .claim("roles", List.of("ROLE_USER"))
                .expiration(java.sql.Timestamp.from(expiry))
                .signWith(key)
                .compact();
    }
}
