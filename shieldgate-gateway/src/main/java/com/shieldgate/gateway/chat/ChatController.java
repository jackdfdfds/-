package com.shieldgate.gateway.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import com.shieldgate.gateway.privacy.PrivacyAdvisor;
import com.shieldgate.gateway.privacy.Pseudonyms;
import com.shieldgate.gateway.security.PromptGuard;
import com.shieldgate.gateway.security.TokenVerifier;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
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
            produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public Mono<Void> chat(@RequestBody(required = false) Mono<byte[]> body, ServerWebExchange exchange) {
        var response = exchange.getResponse();
        var headers = response.getHeaders();
        var audit = ManagedAudit.get(exchange);
        var id = audit.id;
        headers.setCacheControl(CacheControl.noStore());
        headers.set("X-Accel-Buffering", "no");
        var streaming = new AtomicBoolean();
        var started = new AtomicBoolean();
        long start = System.nanoTime();
        Flux<String> events = Flux.defer(() -> {
            var caller = tokens.verify(exchange.getRequest().getHeaders());
            audit.caller = caller;
            if (!slots.tryAcquire()) return Flux.error(new Failure(429, "streams_exceeded"));
            return body.switchIfEmpty(Mono.error(invalid()))
                    .publishOn(Schedulers.parallel())
                    .map(ChatController::parse)
                    .flatMapMany(input -> {
                        var type = input.streaming() ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON;
                        var accept = exchange.getRequest().getHeaders().getAccept();
                        if (!accept.isEmpty() && accept.stream().noneMatch(a -> a.isCompatibleWith(type) && a.getQualityValue() > 0)) {
                            return Flux.error(new Failure(406, "not_acceptable"));
                        }
                        return guard.check(input.inspection(), caller.internalRead()).flatMapMany(mode -> {
                            audit.guard = mode == PromptGuard.Mode.FULL ? "full" : "degraded";
                            headers.set("X-ShieldGate-Guard", audit.guard);
                            headers.setContentType(type);
                            streaming.set(input.streaming());
                            var chat = new Conversation(id, caller, input.limit());
                            audit.conversation = chat;
                            var text = ai.prompt(input.prompt()).stream().chatResponse()
                                    .map(part -> part.getResult().getOutput().getText())
                                    .doOnNext(part -> {
                                        if (started.compareAndSet(false, true)) {
                                            metrics.timer("shieldgate.first.text")
                                                    .record(Duration.ofNanos(System.nanoTime() - start));
                                        }
                                    })
                                    .contextWrite(ctx -> ctx.put(Conversation.class, chat)
                                            .put(Pseudonyms.class, new Pseudonyms()));
                            if (!input.streaming()) {
                                return text.collect(StringBuilder::new, StringBuilder::append)
                                        .map(all -> completion(chat, all.toString())).flux();
                            }
                            return text.map(part -> frame(id, Map.of("content", part), null))
                                    .concatWith(Flux.defer(() -> end(chat)));
                        });
                    })
                    .takeUntilOther(Mono.delay(Duration.ofSeconds(120))
                            .flatMap(t -> Mono.error(new Failure(504, "stream_deadline"))))
                    .doFinally(signal -> slots.release());
        });
        var frames = events.doOnCancel(() -> {
            // The HTTP writer itself can complete normally after cancelling the body publisher.
            audit.cancelled = true;
            metrics.counter("shieldgate.cancelled").increment();
        }).onErrorResume(error -> {
            Failure failure = safeFailure(error);
            if ("prompt_rejected".equals(failure.getMessage())
                    || (audit.conversation != null && "blocked".equals(audit.conversation.toolResult))) {
                audit.guard = "rejected";
            }
            if ("guard_unavailable".equals(failure.getMessage())) audit.guard = "unavailable";
            if (!response.isCommitted() && (!streaming.get() || !started.get())) {
                streaming.set(false);
                if ("rejected".equals(audit.guard) || "unavailable".equals(audit.guard)) {
                    headers.set("X-ShieldGate-Guard", audit.guard);
                }
                headers.setContentType(MediaType.APPLICATION_JSON);
                response.setStatusCode(HttpStatusCode.valueOf(failure.status()));
                if (failure.status() == 401) headers.set("WWW-Authenticate", "Bearer");
            }
            metrics.counter("shieldgate.rejected", "code", failure.getMessage()).increment();
            log.info("managed.error requestId={} code={} type={}", id, failure.getMessage(),
                    error.getClass().getSimpleName());
            var code = failure.getMessage();
            if (streaming.get()) return Flux.just(Json.encode(Map.of("error", Map.of("code", code))));
            String type = switch (failure.status()) {
                case 401 -> "authentication_error";
                case 403 -> "permission_error";
                case 429 -> "rate_limit_error";
                default -> failure.status() >= 500 ? "server_error" : "invalid_request_error";
            };
            return Flux.just(Json.encode(Map.of("error", Map.of("code", code, "type", type, "message", code))));
        });
        return response.writeAndFlushWith(frames.map(data -> Mono.fromSupplier(() -> response.bufferFactory()
                        .wrap((streaming.get() ? "data: " + data + "\n\n" : data).getBytes(StandardCharsets.UTF_8)))));
    }

    private record Input(Prompt prompt, String inspection, int limit, boolean streaming) {}

    private static Input parse(byte[] bytes) {
        try {
            var request = Json.MAPPER.readTree(bytes);
            var messages = request.path("messages");
            if (!Json.only(request, "model", "messages", "stream", "max_tokens")
                    || (request.has("stream") && !request.path("stream").isBoolean())
                    || (request.has("model") && !"shieldgate".equals(request.path("model").asString("")))
                    || !messages.isArray() || messages.isEmpty() || messages.size() > 9 || messages.size() % 2 == 0)
                throw invalid();
            List<Message> history = new ArrayList<>();
            var inspection = new StringBuilder();
            for (var item : messages) {
                boolean user = history.size() % 2 == 0;
                if (!Json.only(item, "role", "content") || !item.path("content").isString()
                        || !(user ? "user" : "assistant").equals(item.path("role").asString(""))) throw invalid();
                String text = item.path("content").asString();
                if (text.isBlank()) throw invalid();
                if (!history.isEmpty()) inspection.append('\n');
                inspection.append(text);
                if (inspection.length() > 8192) throw new Failure(413, "prompt_too_long");
                history.add(user ? new UserMessage(text) : new AssistantMessage(text));
            }
            int limit = request.has("max_tokens") ? request.path("max_tokens").asInt(-1) : 512;
            if ((request.has("max_tokens") && !request.path("max_tokens").isInt()) || limit < 1 || limit > 2048)
                throw invalid();
            return new Input(new Prompt(history), inspection.toString(), limit, request.path("stream").asBoolean(false));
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

    private static String completion(Conversation chat, String text) {
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("id", chat.id);
        result.put("object", "chat.completion");
        result.put("created", java.time.Instant.now().getEpochSecond());
        result.put("model", "shieldgate");
        result.put("choices", List.of(Map.of("index", 0, "finish_reason", chat.finish,
                "message", Map.of("role", "assistant", "content", text))));
        if (!chat.usage().isEmpty()) result.put("usage", chat.usage());
        return Json.encode(result);
    }

    private static Flux<String> end(Conversation chat) {
        String finish = frame(chat.id, Map.of(), chat.finish);
        if (chat.usage().isEmpty()) return Flux.just(finish, "[DONE]");
        return Flux.just(finish, Json.encode(Map.of("id", chat.id, "choices", List.of(), "usage", chat.usage())),
                "[DONE]");
    }
}
