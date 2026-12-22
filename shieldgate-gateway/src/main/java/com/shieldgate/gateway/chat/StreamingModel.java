package com.shieldgate.gateway.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.shieldgate.gateway.privacy.PrivacyAdvisor;
import com.shieldgate.gateway.quota.Quota;
import com.shieldgate.gateway.tools.McpTools;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Explicit OpenAI streaming subset. No provider SDK retries or automatic tool execution. */
@Service
public final class StreamingModel implements ChatModel {
    private static final int TOOL_RESULT_ALLOWANCE = 128;
    // Keys only come from the two fixed local schemas, never from model-supplied names.
    private final Map<List<Map<String, Object>>, Integer> schemaTokens = new ConcurrentHashMap<>();
    private final ModelBackend backend;
    private final Quota quota;
    private final McpTools tools;

    StreamingModel(ModelBackend backend, Quota quota, McpTools tools) {
        this.backend = backend;
        this.quota = quota;
        this.tools = tools;
    }

    @Override public ChatResponse call(Prompt prompt) { throw new UnsupportedOperationException("stream only"); }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.deferContextual(context -> {
            Conversation chat = context.get(Conversation.class);
            List<Map<String, Object>> messages = new ArrayList<>();
            for (var message : prompt.getInstructions()) {
                messages.add(Map.of("role", message instanceof UserMessage ? "user" : "assistant",
                        "content", message.getText()));
            }
            return round(chat, messages, null).map(PrivacyAdvisor::chunk);
        });
    }

    // Short ASCII words and punctuation average fewer tokens than CJK characters.
    // This is a reservation heuristic. Redis always reconciles against validated provider usage.
    static int estimateText(String text) {
        int units = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            units += c < 128 ? 1 : 3;
        }
        return (units + 2) / 3;
    }

    private Flux<String> round(Conversation chat, List<Map<String, Object>> messages, Mono<String> pendingTool) {
        boolean first = pendingTool == null;
        var body = new LinkedHashMap<String, Object>();
        body.put("messages", messages);
        body.put("max_tokens", chat.maxTokens);
        var definitions = first ? tools.definitions(chat.caller) : List.<Map<String, Object>>of();
        if (!definitions.isEmpty()) body.put("tools", definitions);
        backend.configure(body);

        int schema = definitions.isEmpty() ? 0
                : schemaTokens.computeIfAbsent(definitions, d -> estimateText(Json.encode(d)));
        // Hold room for the redacted preview before executing the read-only tool.
        int estimate = chat.maxTokens + estimateText(Json.encode(messages)) + schema
                + (first ? 0 : TOOL_RESULT_ALLOWANCE);
        var events = new ModelEvents();
        var preamble = new StringBuilder();
        return quota.<String>limit(chat.caller.tenant(), backend.model(), chat.id + (first ? ":1" : ":2"),
                estimate, lease -> {
            // The tool publishes only after its checked, redacted content is in messages.
            var ready = first ? Mono.<Void>empty() : pendingTool.flatMap(ignored ->
                    quota.ensureTokens(lease, chat.maxTokens + estimateText(Json.encode(messages))));
            return ready.thenMany(Flux.defer(() -> backend.stream(chat.id, Json.MAPPER.writeValueAsBytes(body),
                            () -> { lease.dispatch(); chat.awaitingUsage = true; },
                            () -> { lease.rejected(); chat.awaitingUsage = false; })))
                    .map(event -> {
                        String part = events.accept(event);
                        if (events.usage() != null) lease.record(events.usage().total());
                        if (!definitions.isEmpty()) preamble.append(part);
                        return part;
                    }).takeUntil(part -> events.done())
                    .filter(part -> !part.isEmpty())
                    .onErrorMap(e -> !(e instanceof Failure), e -> Failure.upstream());
        }).concatWith(Flux.defer(() -> {
            if (!events.done()) return Flux.error(Failure.upstream());
            chat.addUsage(events.usage());
            if (events.tool() == null) {
                chat.finish = events.finish();
                return Flux.empty();
            }
            if (!first) throw Failure.denied();
            chat.tool = switch (events.tool()) {
                case "get_ticket", "export_tickets" -> events.tool();
                default -> "unknown";
            };
            chat.toolResult = "denied";
            // Prepare validates the model's arguments immediately. The cold publisher
            // below is subscribed only after the second atomic RPM/TPM reservation.
            var permitted = tools.prepare(chat.caller, events.tool(), events.arguments());
            chat.toolResult = "not_executed";
            var function = Map.of("name", events.tool(), "arguments", events.arguments());
            var call = Map.of("id", events.callId(), "type", "function", "function", function);
            var assistant = new LinkedHashMap<String, Object>();
            assistant.put("role", "assistant");
            if (!preamble.isEmpty()) assistant.put("content", preamble.toString());
            assistant.put("tool_calls", List.of(call));
            messages.add(assistant);
            var tool = new LinkedHashMap<String, Object>();
            tool.put("role", "tool");
            tool.put("tool_call_id", events.callId());
            messages.add(tool);
            var result = permitted.doOnSubscribe(s -> chat.toolResult = "started")
                    .doOnSuccess(r -> chat.toolResult = "success")
                    .doOnError(e -> chat.toolResult = McpTools.failureResult(e))
                    .doOnNext(r -> tool.put("content", r));
            return round(chat, messages, result);
        }));
    }
}
