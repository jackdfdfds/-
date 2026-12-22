package com.shieldgate.gateway.tools;

import java.time.Duration;
import java.util.function.BiFunction;

import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.chat.Json;
import com.shieldgate.gateway.privacy.Pseudonyms;
import com.shieldgate.gateway.security.Caller;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Guard both overloads, including direct calls that bypass model discovery. */
public final class AuthorizedTool implements ToolCallback {
    private final ToolDefinition definition;
    private final BiFunction<String, ToolContext, Mono<String>> delegate;

    public AuthorizedTool(ToolCallback delegate) {
        this(delegate.getToolDefinition(), (input, context) ->
                Mono.fromCallable(() -> delegate.call(input, context)).subscribeOn(Schedulers.boundedElastic()));
    }

    AuthorizedTool(ToolDefinition definition, BiFunction<String, ToolContext, Mono<String>> delegate) {
        this.definition = definition;
        this.delegate = delegate;
    }

    @Override public ToolDefinition getToolDefinition() { return definition; }

    @Override public String call(String input) { throw Failure.denied(); }

    @Override
    public String call(String input, ToolContext context) {
        // Compatibility entry for synchronous Spring AI callers only.
        return prepare(input, context).block(Duration.ofSeconds(7));
    }

    // Authorize immediately. Never issue an RPC until the gateway has reserved the next round.
    Mono<String> prepare(String input, ToolContext context) {
        if (context == null || !(context.getContext().get("caller") instanceof Caller caller)) {
            throw Failure.denied();
        }
        var args = ToolPolicy.authorize(caller, getToolDefinition(), input);
        return Mono.defer(() -> delegate.apply(Json.encode(args), context))
                .filter(result -> result.length() <= 4096)
                .switchIfEmpty(Mono.error(new Failure(502, "invalid_tool_result")))
                .map(Pseudonyms::redact);
    }
}
