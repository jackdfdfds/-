package com.shieldgate.gateway.chat;

import java.util.Map;

import com.shieldgate.gateway.security.Caller;

/** Lifecycle of one HTTP subscription. Rounds execute sequentially. */
final class Conversation {
    final String id;
    final Caller caller;
    final int maxTokens;
    private int input;
    private int output;
    private boolean complete = true;
    private int rounds;
    // An authorized tool or a Redis reservation alone does not imply a model dispatch.
    volatile boolean awaitingUsage;
    String finish = "stop";
    String tool = "none";
    String toolResult = "none";

    Conversation(String id, Caller caller, int maxTokens) {
        this.id = id;
        this.caller = caller;
        this.maxTokens = maxTokens;
    }

    void addUsage(ModelEvents.Usage usage) {
        rounds++;
        if (usage == null) {
            complete = false;
        } else {
            input += usage.prompt();
            output += usage.completion();
        }
        awaitingUsage = false;
    }

    String auditedTokens() {
        if (!complete || rounds == 0 || awaitingUsage) return "unknown";
        return Integer.toString(input + output);
    }

    Map<String, Integer> usage() {
        return complete ? Map.of("prompt_tokens", input, "completion_tokens", output, "total_tokens", input + output)
                : Map.of();
    }
}
