package com.shieldgate.gateway.chat;

import java.util.Set;

import tools.jackson.databind.JsonNode;

/** One text choice and at most one function call per round. Only content is streamed. */
final class ModelEvents {
    record Usage(int prompt, int completion) {
        int total() { return prompt + completion; }
    }

    private int eventCount;
    private int characters;
    private String finish;
    private String callId;
    private String tool;
    private final StringBuilder arguments = new StringBuilder();
    private Usage usage;
    private boolean done;

    String accept(String event) {
        if (done || ++eventCount > 8192) throw Failure.upstream();
        if (event.isBlank()) return "";
        if ("[DONE]".equals(event)) {
            if (finish == null || ("tool_calls".equals(finish) != (tool != null))) throw Failure.upstream();
            if (tool != null && (callId == null || arguments.isEmpty())) throw Failure.upstream();
            done = true;
            return "";
        }
        JsonNode body = Json.MAPPER.readTree(event);
        JsonNode choices = body.path("choices");
        if (body.has("error") || !choices.isArray() || choices.size() > 1) throw Failure.upstream();
        if (choices.isEmpty()) {
            // OpenAI-style providers and the local simulator send a separate usage event.
            if (body.hasNonNull("usage")) recordUsage(body.path("usage"));
            return "";
        }
        JsonNode choice = choices.path(0);
        JsonNode delta = choice.path("delta");
        if (finish != null || !delta.isObject() || !zero(choice.path("index"))) throw Failure.upstream();

        String text = "";
        if (delta.hasNonNull("content")) {
            if (!delta.path("content").isString()) throw Failure.upstream();
            text = delta.path("content").asString();
            if (callId != null && !text.isEmpty()) throw Failure.upstream();
            characters += text.length();
            if (characters > 65536) throw Failure.upstream();
        }
        if (delta.hasNonNull("tool_calls")) {
            if (!text.isEmpty()) throw Failure.upstream();
            collectTool(delta.path("tool_calls"));
        }
        if (choice.hasNonNull("finish_reason")) {
            finish = choice.path("finish_reason").asString("");
            if (!Set.of("stop", "length", "tool_calls").contains(finish)) throw Failure.upstream();
        }
        // DeepSeek attaches usage to the terminal choice, before [DONE].
        if (body.hasNonNull("usage")) recordUsage(body.path("usage"));
        return text;
    }

    private void recordUsage(JsonNode value) {
        if (usage != null || finish == null) throw Failure.upstream();
        var measured = new Usage(tokens(value, "prompt_tokens"), tokens(value, "completion_tokens"));
        if (measured.total() < 1 || tokens(value, "total_tokens") != measured.total()) throw Failure.upstream();
        usage = measured;
    }

    private void collectTool(JsonNode calls) {
        if (!calls.isArray() || calls.size() != 1) throw Failure.upstream();
        var call = calls.path(0);
        var function = call.path("function");
        if (!zero(call.path("index")) || !function.isObject()) throw Failure.upstream();
        if (callId == null) {
            callId = call.path("id").asString("");
            tool = function.path("name").asString("");
            if (!call.path("id").isString() || !function.path("name").isString()
                    || !callId.matches("[A-Za-z0-9_.:-]{1,128}") || !tool.matches("[A-Za-z0-9_]{1,64}")
                    || !"function".equals(call.path("type").asString(""))) throw Failure.upstream();
        } else if (!continuation(call, "id", callId) || !continuation(call, "type", "function")
                || !continuation(function, "name", tool)) {
            throw Failure.upstream();
        }
        if (function.hasNonNull("arguments")) {
            if (!function.path("arguments").isString()) throw Failure.upstream();
            arguments.append(function.path("arguments").asString());
            if (arguments.length() > 2048) throw Failure.denied();
        }
    }

    private static boolean continuation(JsonNode node, String key, String expected) {
        if (!node.hasNonNull(key)) return true;
        var value = node.path(key);
        return value.isString() && (value.asString().isEmpty() || expected.equals(value.asString()));
    }

    private static boolean zero(JsonNode node) {
        return node.isInt() && node.asInt() == 0;
    }

    private static int tokens(JsonNode value, String field) {
        var n = value.path(field);
        if (!n.isInt() || n.asInt() < 0 || n.asInt() > 10000000) throw Failure.upstream();
        return n.asInt();
    }

    boolean done() { return done; }
    String finish() { return finish; }
    String callId() { return callId; }
    String tool() { return tool; }
    String arguments() { return arguments.toString(); }
    Usage usage() { return usage; }
}
