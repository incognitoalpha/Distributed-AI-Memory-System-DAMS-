package com.aimemory.gateway.filter;

import com.aimemory.gateway.config.RateLimitConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    private ReactiveStringRedisTemplate redisTemplate;
    private GatewayFilterChain chain;
    private RateLimitFilter filter;
    private MockServerWebExchange exchange;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveStringRedisTemplate.class);
        chain = mock(GatewayFilterChain.class);
        RateLimitConfig config = new RateLimitConfig();
        filter = new RateLimitFilter(redisTemplate, config);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/memories").build();
        exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put("tenantId", UUID.randomUUID());
    }

    @Test
    void filter_allowsRequestWhenAllowedAndInvokesChainOnce() {
        when(redisTemplate.execute(anyScript(), anyList(), anyList())).thenReturn(Flux.just(1L));
        when(chain.filter(any())).thenReturn(Mono.empty());

        filter.filter(exchange, chain).block();

        verify(chain, times(1)).filter(exchange);
    }

    @Test
    void filter_returns429WhenDeniedWithoutInvokingChain() {
        when(redisTemplate.execute(anyScript(), anyList(), anyList())).thenReturn(Flux.just(0L));

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
        verify(chain, never()).filter(any());
    }

    @Test
    void filter_allowsRequestOnceWhenRedisReturnsEmpty() {
        when(redisTemplate.execute(anyScript(), anyList(), anyList())).thenReturn(Flux.empty());
        when(chain.filter(any())).thenReturn(Mono.empty());

        filter.filter(exchange, chain).block();

        verify(chain, times(1)).filter(exchange);
    }

    @Test
    void filter_allowsRequestOnceWhenRedisFails() {
        when(redisTemplate.execute(anyScript(), anyList(), anyList()))
                .thenReturn(Flux.error(new RuntimeException("redis down")));
        when(chain.filter(any())).thenReturn(Mono.empty());

        filter.filter(exchange, chain).block();

        verify(chain, times(1)).filter(exchange);
    }

    @Test
    void filter_doesNotRetryDownstreamErrors() {
        when(redisTemplate.execute(anyScript(), anyList(), anyList())).thenReturn(Flux.just(1L));
        when(chain.filter(any())).thenReturn(Mono.error(new IllegalStateException("downstream failure")));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> filter.filter(exchange, chain).block());

        assertEquals("downstream failure", ex.getMessage());
        verify(chain, times(1)).filter(exchange);
    }

    @SuppressWarnings("unchecked")
    private static RedisScript<Long> anyScript() {
        return any(RedisScript.class);
    }
}
