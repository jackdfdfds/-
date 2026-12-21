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
