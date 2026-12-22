package com.shieldgate.gateway.chat;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;

class ModelEventsTest {
    private static final String USAGE =
            "{\"prompt_tokens\":7,\"completion_tokens\":3,\"total_tokens\":10,\"prompt_cache_hit_tokens\":0}";

    @Test
    void readsInlineDeepSeekUsageAndKeepsReasoningOutOfVisibleText() {
        var events = new ModelEvents();
        assertEquals("", events.accept("""
                {"choices":[{"index":0,"delta":{"role":"assistant","content":"","reasoning_content":"internal"},
                "finish_reason":null}],"usage":null}"""));
        assertEquals("好", events.accept("""
                {"choices":[{"index":0,"delta":{"content":"好"},"finish_reason":null}],"usage":null}"""));
        assertEquals("", events.accept("""
                {"choices":[{"index":0,"delta":{"content":""},"finish_reason":"stop"}],"usage":%s}
                """.formatted(USAGE)));
        assertEquals(10, events.usage().total());
        assertFalse(events.done());
        assertEquals("", events.accept("[DONE]"));
        assertTrue(events.done());
    }

    @Test
    void acceptsSeparateUsageAndRejectsEarlyOrDuplicateAccounting() {
        String receipt = "{\"choices\":[],\"usage\":" + USAGE + "}";
        var events = new ModelEvents();
        assertThrows(Failure.class, () -> events.accept(receipt));
        assertThrows(Failure.class, () -> new ModelEvents().accept("""
                {"choices":[{"index":0,"delta":{"content":"x"},"finish_reason":null}],"usage":%s}
                """.formatted(USAGE)));
        events.accept("{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}");
        events.accept(receipt);
        assertEquals(10, events.usage().total());
        assertThrows(Failure.class, () -> events.accept(receipt));
    }

    @Test
    void acceptsEmptyContentOnToolFinishButNeverLeaksToolArguments() {
        var events = new ModelEvents();
        assertEquals("", events.accept("""
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",
                "function":{"name":"get_ticket","arguments":"{}"}}]},"finish_reason":null}]}"""));
        assertEquals("", events.accept("""
                {"choices":[{"index":0,"delta":{"content":""},"finish_reason":"tool_calls"}],"usage":%s}
                """.formatted(USAGE)));
        assertEquals("", events.accept("[DONE]"));
        assertEquals("get_ticket", events.tool());
        assertEquals(10, events.usage().total());
    }

    @Test
    void sseCodecReassemblesSplitUtf8CommentsMultipleEventsAndMultilineData() {
        byte[] wire = (": ping\r\ndata: {\"choices\":\r\ndata: [{\"index\":0,\"delta\":{\"content\":\"中文\"}}]}\r\n\r\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
        int split = 0;
        while (wire[split] >= 0) split++;
        int cut = split + 1;
        var server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((req, res) -> res.header("Content-Type", "text/event-stream")
                        .send(Flux.just(Unpooled.wrappedBuffer(Arrays.copyOfRange(wire, 0, cut)),
                                Unpooled.wrappedBuffer(Arrays.copyOfRange(wire, cut, wire.length))), b -> true))
                .bindNow();
        try {
            var events = new ModelEvents();
            var text = WebClient.create("http://127.0.0.1:" + server.port()).get().retrieve()
                    .bodyToFlux(String.class).map(events::accept);
            StepVerifier.create(text).expectNext("中文", "", "").verifyComplete();
            assertTrue(events.done());
            assertNull(events.usage());
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void rejectsInvalidChoiceMissingFinishAndUntrustworthyUsage() {
        for (String bad : List.of("[DONE]", "{}", "{\"choices\":[{},{}]}",
                "{\"choices\":[{\"index\":1,\"delta\":{\"content\":\"foreign\"}}]}",
                "{\"choices\":[],\"usage\":{\"total_tokens\":0}}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[]}}]}")) {
            assertThrows(Failure.class, () -> new ModelEvents().accept(bad));
        }
        var parser = new ModelEvents();
        parser.accept("{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}");
        assertThrows(Failure.class, () -> parser.accept(Json.encode(Map.of("choices", List.of(),
                "usage", Map.of("prompt_tokens", 5, "completion_tokens", 7, "total_tokens", 2)))));
    }

    @Test
    void preambleAndHeartbeatsAreAllowedButToolIdentityMustRemainStable() {
        String start = """
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"type":"function","id":"call:a.1",
                "function":{"name":"get_ticket","arguments":"{"}}]}}]}""";
        String finish = """
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"%s",
                "function":{"name":"%s","arguments":"}"}}]},"finish_reason":"tool_calls"}]}""";
        for (String[] pair : List.of(new String[]{"", ""}, new String[]{"call:a.1", "get_ticket"})) {
            var events = new ModelEvents();
            assertEquals("", events.accept("   "));
            assertEquals("请稍候", events.accept("""
                    {"choices":[{"index":0,"delta":{"content":"请稍候"}}]}"""));
            events.accept(start);
            assertEquals("", events.accept(finish.formatted(pair[0], pair[1])));
            events.accept("[DONE]");
            assertEquals("{}", events.arguments());
        }
        for (String wrong : List.of(finish.formatted("foreign", ""), finish.formatted("", "other"),
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"not allowed\"}}]}")) {
            var parser = new ModelEvents();
            parser.accept(start);
            assertThrows(Failure.class, () -> parser.accept(wrong));
        }
    }

    @Test
    void fragmentedToolArgumentsNeverAppearAsVisibleText() {
        var parser = new ModelEvents();
        assertEquals("", parser.accept("""
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"type":"function","id":"call1",
                  "function":{"name":"get_ticket","arguments":"{"}}]}}]}"""));
        assertEquals("", parser.accept("""
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},
                  "finish_reason":"tool_calls"}]}"""));
        assertEquals("", parser.accept("[DONE]"));
        assertTrue(parser.done());
        assertEquals("get_ticket", parser.tool());
        assertEquals("{}", parser.arguments());
    }
}
