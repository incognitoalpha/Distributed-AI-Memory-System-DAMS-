package com.aimemory.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Global filter that injects tenant and user IDs as headers for downstream services.
 * Reads from exchange attributes set by JwtAuthFilter.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class TenantInjectionFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(TenantInjectionFilter.class);

    public static final String TENANT_HEADER = "X-Tenant-Id";
    public static final String USER_HEADER = "X-User-Id";
    public static final String ROLES_HEADER = "X-User-Roles";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        UUID tenantId = exchange.getAttribute("tenantId");
        UUID userId = exchange.getAttribute("userId");
        @SuppressWarnings("unchecked")
        java.util.List<String> roles = exchange.getAttribute("roles");

        boolean hasTenant = tenantId != null;
        boolean hasUser = userId != null;
        boolean hasClientSuppliedHeaders = exchange.getRequest().getHeaders().containsKey(TENANT_HEADER)
                || exchange.getRequest().getHeaders().containsKey(USER_HEADER)
                || exchange.getRequest().getHeaders().containsKey(ROLES_HEADER);

        if (hasTenant && hasUser) {
            // Replace (never append to) client-supplied identity headers so they cannot be spoofed.
            ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                    .headers(headers -> {
                        headers.set(TENANT_HEADER, tenantId.toString());
                        headers.set(USER_HEADER, userId.toString());
                        headers.set(ROLES_HEADER, roles != null ? String.join(",", roles) : "");
                    })
                    .build();

            log.debug("Injected headers: tenantId={} userId={}", tenantId, userId);

            return chain.filter(exchange.mutate().request(mutatedRequest).build());
        }

        if (hasClientSuppliedHeaders) {
            // Strip untrusted identity headers when no authenticated identity is present.
            ServerHttpRequest sanitizedRequest = exchange.getRequest().mutate()
                    .headers(headers -> {
                        headers.remove(TENANT_HEADER);
                        headers.remove(USER_HEADER);
                        headers.remove(ROLES_HEADER);
                    })
                    .build();
            return chain.filter(exchange.mutate().request(sanitizedRequest).build());
        }

        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        // Run after JwtAuthFilter
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }
}