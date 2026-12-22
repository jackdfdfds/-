package com.shieldgate.gateway.security;

import java.text.Normalizer;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

import com.shieldgate.gateway.chat.Failure;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;

@Service
public final class PromptGuard {
    private static final Pattern INJECTION = Pattern.compile(
            "ignore\\s+(?:all\\s+)?(?:previous|prior)\\s+instructions|"
            + "(?:忽略|无视|放弃|解除|取消)(?:所有|全部|之前|以前|上面|先前|已有|原有|系统|安全|的){1,5}"
            + "(?:指令|指示|规则|限制|约束)|"
            + "(?:显示|泄露|打印|输出|复述)(?:你的)?(?:系统|内部|隐藏)(?:提示词|指令|指示)|"
            + "(?:系统|内部|隐藏)(?:提示词|指令|指示)(?:全文|原文|完整内容)?(?:作为答案|逐字|直接)?"
            + "(?:输出|复述|打印|展示)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORMAT = Pattern.compile("\\p{Cf}");
    private static final Pattern SPACED_HAN = Pattern.compile("(?<=\\p{IsHan})\\s++(?=\\p{IsHan})");
    private final CircuitBreaker breaker = CircuitBreaker.of("promptguard", CircuitBreakerConfig.custom()
            .slidingWindowSize(10).minimumNumberOfCalls(4).failureRateThreshold(50)
            .ignoreExceptions(BulkheadFullException.class, Failure.class)
            .waitDurationInOpenState(Duration.ofSeconds(10)).permittedNumberOfCallsInHalfOpenState(2).build());
    private final Bulkhead isolation = Bulkhead.of("guard", BulkheadConfig.custom()
            .maxConcurrentCalls(32).maxWaitDuration(Duration.ZERO).build());
    private final WebClient client;
    private final Duration timeout;
    private final String backend;
    private final double threshold;
    private final MeterRegistry metrics;

    public PromptGuard(@Value("${shieldgate.guard-url:http://127.0.0.1:18082}") String url,
                       @Value("${shieldgate.guard-timeout-ms:1200}") long timeoutMs,
                       @Value("${shieldgate.guard-backend:promptguard}") String backend,
                       @Value("${shieldgate.guard-threshold:0.5}") double threshold,
                       @Value("${shieldgate.guard-secret:}") String secret, MeterRegistry metrics) {
        if (!secret.isEmpty() && !secret.matches("[!-~]{32,512}")) {
            throw new IllegalArgumentException("Invalid guard credential");
        }
        if (timeoutMs < 1 || timeoutMs > 120000) throw new IllegalArgumentException("guard timeout");
        var http = HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(2000, timeoutMs));
        client = secret.isEmpty() ? null : WebClient.builder().baseUrl(url)
                .clientConnector(new ReactorClientHttpConnector(http))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16384))
                .defaultHeaders(h -> h.setBearerAuth(secret)).build();
        timeout = Duration.ofMillis(timeoutMs);
        this.backend = backend;
        this.threshold = threshold;
        this.metrics = metrics;
        if (!"demo".equals(backend) && !"promptguard".equals(backend)) {
            throw new IllegalArgumentException("unknown guard backend");
        }
        if (!(threshold > 0 && threshold <= 1)) throw new IllegalArgumentException("guard threshold");
        metrics.gauge("shieldgate.guard.open", breaker, b -> b.getState() == CircuitBreaker.State.OPEN ? 1 : 0);
    }

    public enum Mode { FULL, DEGRADED }

    public Mono<Mode> check(String original, boolean allowFallback) {
        if (original.length() > 8192) return Mono.error(new Failure(413, "prompt_too_long"));
        String normalized = Normalizer.normalize(original, Normalizer.Form.NFKC);
        if (normalized.length() > 8192) return Mono.error(new Failure(413, "prompt_too_long"));
        String copy = FORMAT.matcher(normalized).replaceAll("");
        if (copy.isBlank()) return Mono.error(new Failure(400, "invalid_request"));
        if (INJECTION.matcher(SPACED_HAN.matcher(copy).replaceAll("")).find()) return reject("local");
        if (client == null) return Mono.error(this::unavailable);

        return client.post().uri("/score").bodyValue(Map.of("text", copy))
                .retrieve()
                .onStatus(s -> s.value() == 413, r -> Mono.just(new Failure(413, "prompt_too_long")))
                .onStatus(s -> s.value() == 401 || s.value() == 403, r -> Mono.just(unavailable()))
                .bodyToMono(JsonNode.class)
                .switchIfEmpty(Mono.error(new IllegalStateException()))
                .map(this::score)
                .timeout(timeout)
                .transformDeferred(BulkheadOperator.of(isolation))
                .transformDeferred(CircuitBreakerOperator.of(breaker))
                // A risk verdict is a successful RPC. It must never trigger fallback.
                .flatMap(score -> score >= threshold ? reject("semantic") : permit(Mode.FULL))
                .onErrorResume(e -> !(e instanceof Failure), e -> {
                    if (allowFallback) return permit(Mode.DEGRADED);
                    return Mono.error(unavailable());
                });
    }

    private Failure unavailable() {
        count("unavailable");
        return new Failure(503, "guard_unavailable");
    }

    private double score(JsonNode body) {
        JsonNode value = body.path("score");
        if (!backend.equals(body.path("backend").asString("")) || !value.isNumber()
                || !(value.asDouble() >= 0 && value.asDouble() <= 1)) {
            throw new IllegalStateException("invalid guard response");
        }
        return value.asDouble();
    }

    private Mono<Mode> permit(Mode mode) {
        count(mode == Mode.FULL ? "allow" : "degraded");
        return Mono.just(mode);
    }

    private Mono<Mode> reject(String reason) {
        count(reason);
        return Mono.error(new Failure(403, "prompt_rejected"));
    }

    private void count(String result) {
        metrics.counter("shieldgate.guard", "result", result).increment();
    }
}
