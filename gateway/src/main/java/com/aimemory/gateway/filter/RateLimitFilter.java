package com.aimemory.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Rate limiting filter using Redis for per-tenant rate limiting.
 * Implements a token bucket algorithm executed atomically via a Lua script.
 *
 * @author agent
 * @since 1.0.0
 */
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final String TOKEN_BUCKET_SCRIPT = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local capacity = tonumber(ARGV[3])
            local ttl = tonumber(ARGV[4])

            local data = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local ts = tonumber(data[2])
            if tokens == nil or ts == nil then
                tokens = capacity
                ts = now
            end

            local elapsed = math.max(0, now - ts)
            tokens = math.min(capacity, tokens + (elapsed / 1000.0) * rate)

            local allowed = 0
            if tokens >= 1 then
                tokens = tokens - 1
                allowed = 1
            end

            redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', key, ttl)
            return allowed
            """;

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT =
            new DefaultRedisScript<>(TOKEN_BUCKET_SCRIPT, Long.class);

    private final ReactiveStringRedisTemplate redisTemplate;
    private final int requestsPerSecond;
    private final int burstCapacity;

    public RateLimitFilter(
            ReactiveStringRedisTemplate redisTemplate,
            com.aimemory.gateway.config.RateLimitConfig config) {
        this.redisTemplate = redisTemplate;
        this.requestsPerSecond = Math.max(1, config.getRequestsPerSecond());
        this.burstCapacity = Math.max(1, config.getBurstCapacity());
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Skip rate limiting for actuator and auth endpoints
        String path = exchange.getRequest().getPath().value();
        if (path.startsWith("/actuator") || path.startsWith("/auth")) {
            return chain.filter(exchange);
        }

        UUID tenantId = exchange.getAttribute("tenantId");
        if (tenantId == null) {
            return chain.filter(exchange);
        }

        String key = "rate_limit:" + tenantId;
        long nowMillis = System.currentTimeMillis();
        long ttlMillis = Math.max(1000L,
                (long) Math.ceil(1000.0 * burstCapacity / requestsPerSecond));

        return redisTemplate.execute(
                        RATE_LIMIT_SCRIPT,
                        List.of(key),
                        List.of(
                                Long.toString(nowMillis),
                                Integer.toString(requestsPerSecond),
                                Integer.toString(burstCapacity),
                                Long.toString(ttlMillis)))
                .next()
                .flatMap(allowed -> allowed != null && allowed == 0L
                        ? tooManyRequests(exchange)
                        : chain.filter(exchange))
                .switchIfEmpty(Mono.defer(() -> chain.filter(exchange)))
                .onErrorResume(e -> {
                    log.warn("Rate limit check failed, allowing request: {}", e.getMessage());
                    return chain.filter(exchange);
                });
    }

    private Mono<Void> tooManyRequests(ServerWebExchange exchange) {
        log.warn("Rate limit exceeded");
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        exchange.getResponse().getHeaders().set("Retry-After", "1");
        String body = "{\"error\":\"RATE_LIMIT_EXCEEDED\",\"message\":\"Too many requests\"}";
        return exchange.getResponse().writeWith(Mono.just(
                exchange.getResponse().bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
    }

    @Override
    public int getOrder() {
        // Run after tenant injection
        return Ordered.HIGHEST_PRECEDENCE + 2;
    }

    public record RateLimitProperties(int requestsPerSecond, int burstCapacity) {
    }

    public static class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException() {
            super("Rate limit exceeded");
        }
    }
}
