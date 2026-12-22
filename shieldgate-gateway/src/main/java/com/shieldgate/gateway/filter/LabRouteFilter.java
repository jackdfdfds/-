package com.shieldgate.gateway.filter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** The old teaching route must never become a public model proxy. */
@Component
public final class LabRouteFilter implements GlobalFilter, Ordered {
    private final boolean lab;

    public LabRouteFilter(@Value("${server.address:}") String address,
                          @Value("${shieldgate.lab-enabled:false}") boolean enabled) {
        lab = enabled && "127.0.0.1".equals(address);
    }

    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 10; }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!lab && "mock-chat-sse".equals(RequestTracingGlobalFilter.resolveRouteId(exchange))) {
            exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }
        return chain.filter(exchange);
    }
}
