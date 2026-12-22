package com.shieldgate.gateway.chat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;

import com.shieldgate.gateway.filter.RequestTracingGlobalFilter;
import com.shieldgate.gateway.security.Caller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/** Runs before handler selection, including 406/415 rejections. Never logs raw identity or request data. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
final class ManagedAudit implements WebFilter {
    private static final Logger log = LoggerFactory.getLogger(ManagedAudit.class);
    private static final String KEY = ManagedAudit.class.getName();
    private static final PathPattern CHAT = PathPatternParser.defaultInstance.parse("/v1/chat/completions");
    private final byte[] salt = new SecureRandom().generateSeed(32);
    private final String model;

    ManagedAudit(ModelBackend backend) { model = backend.model(); }

    static final class State {
        final String id = UUID.randomUUID().toString();
        volatile Caller caller;
        volatile Conversation conversation;
        volatile String guard = "not_run";
        volatile boolean cancelled;
        volatile String errorStatus = "unknown";
    }

    static State get(ServerWebExchange exchange) { return exchange.getRequiredAttribute(KEY); }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!CHAT.matches(exchange.getRequest().getPath().pathWithinApplication())) return chain.filter(exchange);
        var state = new State();
        long start = System.nanoTime();
        exchange.getAttributes().put(KEY, state);
        exchange.getAttributes().put(RequestTracingGlobalFilter.REQUEST_ID_ATTRIBUTE, state.id);
        var response = exchange.getResponse();
        response.getHeaders().set(RequestTracingGlobalFilter.REQUEST_ID_HEADER, state.id);
        response.beforeCommit(() -> {
            response.getHeaders().set(RequestTracingGlobalFilter.REQUEST_ID_HEADER, state.id);
            return Mono.empty();
        });
        log.info("managed.start requestId={} model={}", state.id, model);
        return chain.filter(exchange)
                .doOnError(error -> {
                    if (error instanceof ErrorResponse e) state.errorStatus = String.valueOf(e.getStatusCode().value());
                })
                .doFinally(signal -> {
                    var status = response.getStatusCode();
                    var caller = state.caller;
                    var chat = state.conversation;
                    log.info("managed.end requestId={} status={} signal={} durationMs={} tenant={} sub={} role={} "
                                    + "model={} guardMode={} tool={} toolResult={} tokens={}",
                            state.id, status == null ? state.errorStatus : status.value(),
                            state.cancelled ? "cancel" : signal, (System.nanoTime() - start) / 1_000_000,
                            caller == null ? "-" : pseudonym(caller.tenant()),
                            caller == null ? "-" : pseudonym(caller.tenant() + "/" + caller.subject()),
                            caller == null ? "-" : caller.role(), model, state.guard,
                            chat == null ? "none" : chat.tool, chat == null ? "none" : chat.toolResult,
                            chat == null ? "-" : chat.auditedTokens());
                });
    }

    private String pseudonym(String value) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(salt);
            return HexFormat.of().formatHex(hash.digest(value.getBytes(StandardCharsets.UTF_8)), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
