package com.shieldgate.gateway.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.shieldgate.gateway.privacy.PrivacyAdvisor;
import com.shieldgate.gateway.quota.Quota;
import com.shieldgate.gateway.security.PromptGuard;
import com.shieldgate.gateway.tools.McpTools;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/** Explicit OpenAI streaming subset. No provider SDK retries or automatic tool execution. */
@Service
public final class StreamingModel implements ChatModel {
    private final ModelBackend backend;
    private final Quota quota;
    private final McpTools tools;
    private final PromptGuard guard;

    StreamingModel(ModelBackend backend, Quota quota, McpTools tools, PromptGuard guard) {
        this.backend = backend;
        this.quota = quota;
        this.tools = tools;
        this.guard = guard;
    }

    @Override public ChatResponse call(Prompt prompt) { throw new UnsupportedOperationException("stream only"); }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.deferContextual(context -> {
            Conversation chat = context.get(Conversation.class);
            List<Map<String, Object>> messages = new ArrayList<>();
            messages.add(Map.of("role", "user", "content", prompt.getUserMessage().getText()));
            return round(chat, messages, true).map(PrivacyAdvisor::chunk);
        });
    }

    private Flux<String> round(Conversation chat, List<Map<String, Object>> messages, boolean first) {
        var body = new LinkedHashMap<String, Object>();
        body.put("messages", messages);
        body.put("max_tokens", chat.maxTokens);
        var definitions = tools.definitions(chat.caller);
        if (first && !definitions.isEmpty()) {
            body.put("tools", definitions);
        }
        backend.configure(body);
        // UTF-8 byte count is a conservative heuristic for the prompt, not a tokenizer.
        byte[] wire = Json.MAPPER.writeValueAsBytes(body);
        int estimate = wire.length + chat.maxTokens;
        var events = new ModelEvents();
        return quota.<String>limit(chat.caller.tenant(), backend.model(), estimate, lease -> {
            var response = backend.stream(chat.id, wire);
            lease.dispatch();
            return response
                    .map(event -> {
                        String part = events.accept(event);
                        if (events.usage() != null) lease.record(events.usage().total());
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
            if (!first) return Flux.error(Failure.denied());
            return tools.run(chat.caller, events.tool(), events.arguments())
                    .flatMap(result -> guard.check(result, false).thenReturn(result))
                    .flatMapMany(result -> {
                        var function = Map.of("name", events.tool(), "arguments", events.arguments());
                        var call = Map.of("id", events.callId(), "type", "function", "function", function);
                        messages.add(Map.of("role", "assistant", "tool_calls", List.of(call)));
                        messages.add(Map.of("role", "tool", "tool_call_id", events.callId(), "content", result));
                        return round(chat, messages, false);
                    });
        }));
    }
}
