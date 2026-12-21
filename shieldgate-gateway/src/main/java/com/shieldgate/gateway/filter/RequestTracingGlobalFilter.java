package com.shieldgate.gateway.filter;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

@Component
public class RequestTracingGlobalFilter implements GlobalFilter, Ordered {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String REQUEST_ID_ATTRIBUTE = RequestTracingGlobalFilter.class.getName() + ".requestId";

    private static final Logger log = LoggerFactory.getLogger(RequestTracingGlobalFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String requestId = UUID.randomUUID().toString();
        long startNanos = System.nanoTime();

        String routeId = resolveRouteId(exchange);
        String method = exchange.getRequest().getMethod().name();
        String path = resolveSafePath(exchange, routeId);

        AtomicReference<SignalType> bodyWriteSignal = new AtomicReference<>();

        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .headers(headers -> headers.set(REQUEST_ID_HEADER, requestId))
                .build();

        ServerHttpResponse decoratedResponse = new ServerHttpResponseDecorator(exchange.getResponse()) {
            @Override
            public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
                return super.writeWith(Flux.from(body)
                        .doFinally(signal -> bodyWriteSignal.compareAndSet(null, signal)));
            }

            @Override
            public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
                return super.writeAndFlushWith(Flux.from(body)
                        .doFinally(signal -> bodyWriteSignal.compareAndSet(null, signal)));
            }
        };

        decoratedResponse.beforeCommit(() -> {
            decoratedResponse.getHeaders().set(REQUEST_ID_HEADER, requestId);
            return Mono.empty();
        });

        ServerWebExchange mutatedExchange = exchange.mutate()
                .request(mutatedRequest)
                .response(decoratedResponse)
                .build();
        mutatedExchange.getAttributes().put(REQUEST_ID_ATTRIBUTE, requestId);

        log.info("gateway.request.start requestId={} routeId={} method={} path={}",
                requestId, routeId, method, path);

        return chain.filter(mutatedExchange)
                .doFinally(chainSignal -> {
                    long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    HttpStatusCode statusCode = mutatedExchange.getResponse().getStatusCode();
                    String status = statusCode != null ? String.valueOf(statusCode.value()) : "unknown";
                    SignalType effectiveSignal = resolveTerminalSignal(chainSignal, bodyWriteSignal.get());
                    log.info("gateway.request.end requestId={} routeId={} method={} path={} status={} durationMs={} signal={}",
                            requestId, routeId, method, path, status, durationMs, effectiveSignal);
                });
    }

    public static String resolveRouteId(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route != null && StringUtils.hasText(route.getId()) ? route.getId() : "unknown";
    }

    public static String resolveSafePath(ServerWebExchange exchange, String routeId) {
        String matchedPath = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR);
        String matchedRouteId = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR);
        if (StringUtils.hasText(matchedPath) && (matchedRouteId == null || matchedRouteId.equals(routeId))) {
            return matchedPath;
        }
        return "unknown";
    }

    private static SignalType resolveTerminalSignal(SignalType chainSignal, SignalType bodySignal) {
        if (chainSignal == SignalType.CANCEL || chainSignal == SignalType.ON_ERROR) {
            return chainSignal;
        }
        if (bodySignal == SignalType.CANCEL || bodySignal == SignalType.ON_ERROR) {
            return bodySignal;
        }
        return chainSignal;
    }

    @Override
    public int getOrder() {
        // Must run before NettyWriteResponseFilter (-1) so the response decorator and doFinally cover the full SSE write lifecycle.
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
