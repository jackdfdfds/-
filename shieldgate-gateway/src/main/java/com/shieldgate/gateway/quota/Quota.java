package com.shieldgate.gateway.quota;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import com.shieldgate.gateway.chat.Failure;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Counts actual upstream invocations, including the second round of a tool request. */
@Service
public final class Quota {
    private static final RedisScript<Long> MINUTE =
            RedisScript.of("return math.floor(tonumber(redis.call('TIME')[1]) / 60)", Long.class);
    private static final RedisScript<Long> RESERVE =
            RedisScript.of(new ClassPathResource("quota/reserve.lua"), Long.class);
    private static final RedisScript<Long> SETTLE =
            RedisScript.of(new ClassPathResource("quota/settle.lua"), Long.class);
    private final ReactiveStringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final int rpm;
    private final int tpm;

    public Quota(ReactiveStringRedisTemplate redis, MeterRegistry metrics,
                 @Value("${shieldgate.rpm:60}") int rpm, @Value("${shieldgate.tpm:120000}") int tpm) {
        this.redis = redis;
        this.metrics = metrics;
        this.rpm = rpm;
        this.tpm = tpm;
    }

    public static final class Lease {
        private final List<String> keys;
        private final int reserved;
        private volatile boolean dispatched;
        private volatile Integer actual;

        private Lease(List<String> keys, int reserved) {
            this.keys = keys;
            this.reserved = reserved;
        }

        public void dispatch() { dispatched = true; }
        public void record(int tokens) { actual = tokens; }
    }

    public <T> Flux<T> limit(String tenant, String model, int estimate, Function<Lease, Flux<T>> invoke) {
        String group = "sg:{" + tenant + ":" + model + "}:";
        return Flux.usingWhen(
                reserve(group, estimate, true).timeout(Duration.ofSeconds(3))
                        .onErrorMap(e -> !(e instanceof Failure), e -> new Failure(503, "quota_unavailable")),
                lease -> Flux.defer(() -> invoke.apply(lease)),
                this::settle, (lease, error) -> settle(lease), this::settle);
    }

    private Mono<Lease> reserve(String group, int estimate, boolean retry) {
        return redis.execute(MINUTE, List.of(group + "clock"), List.of()).single().flatMap(minute -> {
            var keys = List.of(group + minute, group + minute + ":" + UUID.randomUUID());
            var args = List.of(minute.toString(), String.valueOf(rpm), String.valueOf(tpm),
                    String.valueOf(estimate), "300");
            return redis.execute(RESERVE, keys, args).single().flatMap(code -> {
                if (code == -3 && retry) return reserve(group, estimate, false);
                if (code == -1 || code == -2) {
                    String reason = code == -1 ? "rpm" : "tpm";
                    count(reason);
                    return Mono.error(new Failure(429, reason + "_exceeded"));
                }
                if (code != 1) return Mono.error(new Failure(503, "quota_unavailable"));
                count("reserved");
                return Mono.just(new Lease(keys, estimate));
            });
        });
    }

    private Mono<Void> settle(Lease lease) {
        Integer actual = lease.actual;
        if (lease.dispatched && actual == null) {
            count("missing_usage");
            return Mono.empty();
        }
        int tokens = lease.dispatched ? actual : -1;
        if (tokens >= 0) {
            metrics.summary("shieldgate.quota.absolute.error").record(Math.abs(tokens - lease.reserved));
        }
        return redis.execute(SETTLE, lease.keys, List.of(String.valueOf(tokens), String.valueOf(tpm)))
                .single().timeout(Duration.ofSeconds(2)).retry(1)
                .doOnNext(code -> count(code == 2 ? "overage" : code == 0 ? "duplicate_or_expired"
                        : tokens < 0 ? "released" : "settled"))
                .then()
                .onErrorResume(error -> {
                    // A failed cleanup cannot safely grant credit. Keep the TTL and alert via metrics.
                    count("settlement_failed");
                    return Mono.empty();
                });
    }

    private void count(String outcome) {
        metrics.counter("shieldgate.quota", "result", outcome).increment();
    }
}
