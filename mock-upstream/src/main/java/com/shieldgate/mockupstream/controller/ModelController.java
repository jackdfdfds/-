package com.shieldgate.mockupstream.controller;

import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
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
    private static final Pattern ALIAS = Pattern.compile("\\[\\[SG-[0-9a-f]{32}]]");
    // Independent diagnostic for synthetic inputs. Never echo the matched value in /inspect.
    private static final Pattern IDENTIFIER = Pattern.compile(String.join("|",
            "1[3-9][0-9](?:[ -]?[0-9]{4}){2}", "0[0-9]{2,3}[ -][0-9]{7,8}", "[0-9]{17}[0-9X]", "[A-Z0-9._%+-]+@[A-Z0-9.-]+",
            "QQ[\\h号码账帐是为:=]*+[0-9]{5,12}",
            "(?:微信|WeChat)[\\h号码账帐是为:=]*+(?:ID\\h*+[:=]?\\h*+)?[A-Z][A-Z0-9_-]{5,19}",
            "(?:银行|借记|信用|储蓄)卡[\\h号码是为:=]*+[0-9](?:[ -]?[0-9]){12,18}"
    ), Pattern.CASE_INSENSITIVE);
    private final Duration delay;

    public ModelController(@Value("${mock.delay-ms:12}") long millis) {
        this.delay = Duration.ofMillis(millis);
    }

    @PostMapping(value = "/v1/chat/completions", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestBody JsonNode input, ServerHttpResponse response) {
        JsonNode messages = input.path("messages");
        var last = messages.path(messages.size() - 1);
        boolean second = "tool".equals(last.path("role").asString(""));
        String prompt = messages.path(second ? messages.size() - 3 : messages.size() - 1).path("content").asString("");
        int max = Math.clamp(input.path("max_tokens").asInt(512), 1, 2048);
        List<String> frames = new ArrayList<>();
        String finish = "stop";
        int completion;
        if (!second && prompt.matches("/reject (401|402|403|429|500)")) {
            response.setStatusCode(HttpStatusCode.valueOf(Integer.parseInt(prompt.substring(8))));
            return Flux.empty();
        }
        if (!second && prompt.startsWith("/guided ")) {
            frames.add(choice(Map.of("content", "正在查询。")));
            prompt = "/ticket " + prompt.substring(8);
        }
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
            if (second && prompt.startsWith("/guided ")
                    && !"正在查询。".equals(messages.path(messages.size() - 2).path("content").asString(""))) {
                throw new IllegalStateException("Missing assistant preamble");
            }
            String answer = second ? last.path("content").asString("") : switch (prompt) {
                case "/tools" -> encode(input.path("tools").values().stream()
                        .map(t -> t.path("function").path("name").asString()).toList());
                case "/slow" -> "持续输出中".repeat(160);
                case "/cut" -> "提前中断[[SG-";
                default -> prompt.startsWith("/inspect ")
                        ? inspect(messages.toString())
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

    private static String inspect(String prompt) {
        String normalized = Normalizer.normalize(prompt, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "");
        // UUID digits inside a placeholder cannot be mistaken for a plaintext number.
        String withoutAliases = ALIAS.matcher(normalized).replaceAll("[MASK]");
        return "明文命中=" + IDENTIFIER.matcher(withoutAliases).find()
                + " 假名=" + !withoutAliases.equals(normalized);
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
