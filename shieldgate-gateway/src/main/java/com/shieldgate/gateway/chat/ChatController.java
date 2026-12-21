package com.shieldgate.gateway.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import com.shieldgate.gateway.filter.RequestTracingGlobalFilter;
import com.shieldgate.gateway.privacy.PrivacyAdvisor;
import com.shieldgate.gateway.privacy.Pseudonyms;
import com.shieldgate.gateway.security.PromptGuard;
import com.shieldgate.gateway.security.TokenVerifier;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
public final class ChatController {
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private final ChatClient ai;
    private final TokenVerifier tokens;
    private final PromptGuard guard;
    private final Semaphore slots;
    private final MeterRegistry metrics;

    public ChatController(StreamingModel model, PrivacyAdvisor advisor, TokenVerifier tokens, PromptGuard guard,
                          MeterRegistry metrics, @Value("${shieldgate.max-streams:256}") int concurrency) {
        this.ai = ChatClient.builder(model).defaultAdvisors(advisor).build();
        this.tokens = tokens;
        this.guard = guard;
        this.metrics = metrics;
        slots = new Semaphore(concurrency);
        metrics.gauge("shieldgate.active", slots, s -> concurrency - s.availablePermits());
    }

    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<Void> chat(@RequestBody(required = false) Mono<byte[]> body, ServerWebExchange exchange) {
        var response = exchange.getResponse();
        var headers = response.getHeaders();
        var id = UUID.randomUUID().toString();
        headers.set(RequestTracingGlobalFilter.REQUEST_ID_HEADER, id);
        headers.setCacheControl(CacheControl.noStore());
        headers.set("X-Accel-Buffering", "no");
        headers.setContentType(MediaType.TEXT_EVENT_STREAM);
        var started = new AtomicBoolean();
        var cancelled = new AtomicBoolean();
        long start = System.nanoTime();
        Flux<String> events = Flux.defer(() -> {
            var caller = tokens.verify(exchange.getRequest().getHeaders());
            if (!slots.tryAcquire()) return Flux.error(new Failure(429, "streams_exceeded"));
            return body.switchIfEmpty(Mono.error(invalid()))
                    .publishOn(Schedulers.parallel())
                    .map(ChatController::parse)
                    .flatMapMany(input -> guard.check(input.text(), caller.internalRead()).flatMapMany(mode -> {
                        headers.set("X-ShieldGate-Guard", mode == PromptGuard.Mode.FULL ? "full" : "degraded");
                        var chat = new Conversation(id, caller, input.limit());
                        return ai.prompt(new Prompt(input.text())).stream().chatResponse()
                                .doOnNext(part -> {
                                    if (started.compareAndSet(false, true)) {
                                        metrics.timer("shieldgate.first.text")
                                                .record(Duration.ofNanos(System.nanoTime() - start));
                                    }
                                })
                                .map(part -> frame(id, Map.of("content", part.getResult().getOutput().getText()), null))
                                .concatWith(Flux.defer(() -> end(chat)))
                                .contextWrite(ctx -> ctx.put(Conversation.class, chat)
                                        .put(Pseudonyms.class, new Pseudonyms()));
                    }))
                    .takeUntilOther(Mono.delay(Duration.ofSeconds(120))
                            .flatMap(t -> Mono.error(new Failure(504, "stream_deadline"))))
                    .doFinally(signal -> slots.release());
        });
        var frames = events.doOnCancel(() -> {
            // The HTTP writer itself can complete normally after cancelling the body publisher.
            cancelled.set(true);
            metrics.counter("shieldgate.cancelled").increment();
        }).onErrorResume(error -> {
            Failure failure = safeFailure(error);
            if (!started.get() && !response.isCommitted()) {
                response.setStatusCode(HttpStatusCode.valueOf(failure.status()));
                if (failure.status() == 401) headers.set("WWW-Authenticate", "Bearer");
            }
            metrics.counter("shieldgate.rejected", "code", failure.getMessage()).increment();
            log.info("managed.error requestId={} code={} type={}", id, failure.getMessage(),
                    error.getClass().getSimpleName());
            return Flux.just(Json.encode(Map.of("error", Map.of("code", failure.getMessage()))));
        });
        return response.writeAndFlushWith(frames.map(data -> Mono.fromSupplier(() -> response.bufferFactory()
                        .wrap(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8)))))
                .doFinally(signal -> log.info("managed.end requestId={} status={} signal={} durationMs={}",
                        id, response.getStatusCode() == null ? 200 : response.getStatusCode().value(),
                        cancelled.get() ? "cancel" : signal,
                        (System.nanoTime() - start) / 1_000_000));
    }

    private record Input(String text, int limit) {}

    private static Input parse(byte[] bytes) {
        try {
            var request = Json.MAPPER.readTree(bytes);
            var messages = request.path("messages");
            if (!Json.only(request, "model", "messages", "stream", "max_tokens")
                    || !request.path("stream").isBoolean() || !request.path("stream").asBoolean()
                    || (request.has("model") && !"shieldgate".equals(request.path("model").asString("")))
                    || !messages.isArray() || messages.size() != 1) throw invalid();
            var user = messages.path(0);
            if (!Json.only(user, "role", "content") || !"user".equals(user.path("role").asString(""))
                    || !user.path("content").isString()) throw invalid();
            String text = user.path("content").asString();
            int limit = request.has("max_tokens") ? request.path("max_tokens").asInt(-1) : 512;
            if (text.isBlank() || (request.has("max_tokens") && !request.path("max_tokens").isInt())
                    || limit < 1 || limit > 2048) throw invalid();
            if (text.length() > 8192) throw new Failure(413, "prompt_too_long");
            return new Input(text, limit);
        } catch (tools.jackson.core.JacksonException e) {
            throw invalid();
        }
    }

    private static Failure invalid() { return new Failure(400, "invalid_request"); }

    private static Failure safeFailure(Throwable e) {
        if (e instanceof Failure failure) return failure;
        if (e instanceof DataBufferLimitException || (e instanceof org.springframework.web.server.ResponseStatusException status
                && status.getStatusCode().value() == 413))
            return new Failure(413, "prompt_too_long");
        return new Failure(502, "stream_failed");
    }

    private static String frame(String id, Map<String, String> delta, String finish) {
        var choice = new java.util.LinkedHashMap<String, Object>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        return Json.encode(Map.of("id", id, "object", "chat.completion.chunk", "model", "shieldgate",
                "choices", List.of(choice)));
    }

    private static Flux<String> end(Conversation chat) {
        String finish = frame(chat.id, Map.of(), chat.finish);
        if (chat.usage().isEmpty()) return Flux.just(finish, "[DONE]");
        return Flux.just(finish, Json.encode(Map.of("id", chat.id, "choices", List.of(), "usage", chat.usage())),
                "[DONE]");
    }
}
