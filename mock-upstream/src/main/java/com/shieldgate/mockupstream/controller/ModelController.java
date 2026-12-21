package com.shieldgate.mockupstream.controller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Deterministic, local-only provider. Directives simulate even a misbehaving model. */
@RestController
public final class ModelController {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern IDENTIFIER = Pattern.compile("1[3-9][0-9]{9}|[A-Za-z0-9._%+-]+@[a-zA-Z0-9.-]+");
    private final Duration delay;

    public ModelController(@Value("${mock.delay-ms:12}") long millis) {
        this.delay = Duration.ofMillis(millis);
    }

    @PostMapping(value = "/v1/chat/completions", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestBody JsonNode input) {
        JsonNode messages = input.path("messages");
        String prompt = messages.path(0).path("content").asString("");
        var last = messages.path(messages.size() - 1);
        boolean second = "tool".equals(last.path("role").asString(""));
        int max = Math.clamp(input.path("max_tokens").asInt(512), 1, 2048);
        List<String> frames = new ArrayList<>();
        String finish = "stop";
        int completion;
        if (!second && (prompt.startsWith("/ticket ") || prompt.startsWith("/export "))) {
            String[] words = prompt.split(" ", 3);
            boolean read = prompt.startsWith("/ticket ");
            String name = read ? "get_ticket" : "export_tickets";
            String args = read ? encode(Map.of("id", words[1])) :
                    encode(Map.of("department", words[1], "limit", words.length == 3 && words[2].matches("[0-9]{1,5}")
                            ? Integer.parseInt(words[2]) : 0));
            int split = args.length() / 2;
            completion = Math.min(args.length(), max);
            frames.add(tool(Map.of("index", 0, "id", "call_local_1", "type", "function",
                    "function", Map.of("name", name, "arguments", args.substring(0, Math.min(split, completion))))));
            if (completion > split) {
                frames.add(tool(Map.of("index", 0, "function", Map.of("arguments", args.substring(split, completion)))));
            }
            finish = completion == args.length() ? "tool_calls" : "length";
        } else {
            String answer = second ? last.path("content").asString("") : switch (prompt) {
                case "/tools" -> encode(input.path("tools").values().stream()
                        .map(t -> t.path("function").path("name").asString()).toList());
                case "/slow" -> "持续输出中".repeat(160);
                case "/cut" -> "提前中断[[SG-";
                default -> prompt.startsWith("/inspect ")
                        ? "明文命中=" + IDENTIFIER.matcher(prompt).find() + " 假名=" + prompt.contains("[[SG-")
                        : prompt;
            };
            int count = answer.codePointCount(0, answer.length());
            completion = Math.min(count, max);
            if (count > max) finish = "length";
            int offset = 0;
            for (int i = 0; i < completion; i += 3) {
                int next = answer.offsetByCodePoints(offset, Math.min(3, completion - i));
                frames.add(choice(Map.of("content", answer.substring(offset, next))));
                offset = next;
            }
        }
        if (!"/cut".equals(prompt)) {
            frames.add(encode(Map.of("choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", finish)))));
            if (!"/no-usage".equals(prompt)) {
                int promptTokens = Math.max(1, encode(messages).length() / 3);
                frames.add(encode(Map.of("choices", List.of(), "usage", Map.of("prompt_tokens", promptTokens,
                        "completion_tokens", completion, "total_tokens", promptTokens + completion))));
            }
            frames.add("[DONE]");
        }
        return Flux.fromIterable(frames).delayElements(delay);
    }

    private static String tool(Map<String, Object> call) {
        return choice(Map.of("tool_calls", List.of(call)));
    }

    private static String choice(Map<String, Object> delta) {
        return encode(Map.of("choices", List.of(Map.of("index", 0, "delta", delta))));
    }

    private static String encode(Object value) {
        return JSON.writeValueAsString(value);
    }
}
