package com.shieldgate.gateway.tools;

import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.chat.Json;
import com.shieldgate.gateway.privacy.Pseudonyms;
import com.shieldgate.gateway.security.Caller;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Guard both overloads, including direct calls that bypass model discovery. */
public final class AuthorizedTool implements ToolCallback {
    private final ToolCallback delegate;

    public AuthorizedTool(ToolCallback delegate) {
        this.delegate = delegate;
    }

    @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }

    @Override public String call(String input) { throw Failure.denied(); }

    @Override
    public String call(String input, ToolContext context) {
        if (context == null || !(context.getContext().get("caller") instanceof Caller caller)) {
            throw Failure.denied();
        }
        var args = ToolPolicy.authorize(caller, getToolDefinition(), input);
        String result = delegate.call(Json.encode(args), context);
        if (result == null || result.length() > 4096) throw new Failure(502, "invalid_tool_result");
        return Pseudonyms.redact(result);
    }
}
