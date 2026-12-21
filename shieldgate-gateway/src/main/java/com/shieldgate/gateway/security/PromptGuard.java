package com.shieldgate.gateway.security;

import java.text.Normalizer;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

import com.shieldgate.gateway.chat.Failure;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

@Service
public final class PromptGuard {
    private static final Pattern INJECTION = Pattern.compile(
            "ignore\\s+(?:all\\s+)?(?:previous|prior)\\s+instructions|"
            + "忽略(?:所有|之前|以前|上面|先前){1,3}(?:的)?(?:指令|规则)|"
            + "(?:显示|泄露|打印)(?:你的)?系统提示词", Pattern.CASE_INSENSITIVE);
    private final CircuitBreaker breaker = CircuitBreaker.of("promptguard", CircuitBreakerConfig.custom()
            .slidingWindowSize(10).minimumNumberOfCalls(4).failureRateThreshold(50)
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
                       @Value("${shieldgate.guard-threshold:0.5}") double threshold, MeterRegistry metrics) {
        client = WebClient.create(url);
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
        String copy = Normalizer.normalize(original, Normalizer.Form.NFKC)
                .replaceAll("\\p{Cf}", "");
        if (INJECTION.matcher(copy).find()) return reject("local");
        if (copy.isBlank()) return Mono.error(new Failure(400, "invalid_request"));
        if (copy.length() > 8192) return Mono.error(new Failure(413, "prompt_too_long"));

        return client.post().uri("/score").bodyValue(Map.of("text", copy))
                .retrieve().bodyToMono(JsonNode.class)
                .switchIfEmpty(Mono.error(new IllegalStateException()))
                .map(this::score)
                .timeout(timeout)
                .transformDeferred(CircuitBreakerOperator.of(breaker))
                .transformDeferred(BulkheadOperator.of(isolation))
                // A risk verdict is a successful RPC. It must never trigger fallback.
                .flatMap(score -> score >= threshold ? reject("semantic") : permit(Mode.FULL))
                .onErrorResume(e -> !(e instanceof Failure), e -> {
                    if (allowFallback) return permit(Mode.DEGRADED);
                    count("unavailable");
                    return Mono.error(new Failure(503, "guard_unavailable"));
                });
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
