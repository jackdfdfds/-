package com.shieldgate.gateway.chat;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;

class ModelBackendTest {
    @Test
    void reservationUsesDifferentWeightsForAsciiAndCjk() {
        assertEquals(2, StreamingModel.estimateText("abcdef"));
        assertEquals(3, StreamingModel.estimateText("你好abc"));
        assertEquals(2, StreamingModel.estimateText("😃"));
    }

    @Test
    void deepSeekUsesAValidatedModelAndNonThinkingStream() {
        var backend = new ModelBackend("deepseek", "", "http://localhost", "", "test-fixture");
        var body = new HashMap<String, Object>();
        body.put("tools", List.of("sample"));
        backend.configure(body);
        assertEquals("deepseek-flash", body.get("model"));
        assertEquals(Map.of("type", "disabled"), body.get("thinking"));
        assertEquals(Map.of("include_usage", true), body.get("stream_options"));
        assertEquals(true, body.get("stream"));
        assertFalse(body.containsKey("parallel_tool_calls"));
        assertFalse(Json.encode(body).contains("test-fixture"));
        assertEquals("deepseek-v4-pro",
                new ModelBackend("deepseek", "deepseek-v4-pro", "", "", "fixture").model());
        assertThrows(IllegalArgumentException.class,
                () -> new ModelBackend("deepseek", "other", "", "", "fixture"));
        assertThrows(IllegalArgumentException.class,
                () -> new ModelBackend("deepseek", "", "", "wrong-provider", " "));
    }

    @Test
    void compatibleEndpointNeverInheritsDeepSeekCredentialsAndHidesUpstreamErrors() {
        var auth = new AtomicReference<String>();
        var path = new AtomicReference<String>();
        var server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((req, res) -> {
                    auth.set(req.requestHeaders().get("Authorization"));
                    path.set(req.uri());
                    return res.status(402).sendString(Mono.just("private provider details"));
                }).bindNow();
        try {
            var backend = new ModelBackend("compatible", "", "http://127.0.0.1:" + server.port(),
                    "", "test-fixture");
            var phase = new AtomicReference<>("reserved");
            StepVerifier.create(backend.stream("test", new byte[0],
                            () -> phase.set("writing"), () -> phase.compareAndSet("writing", "rejected")))
                    .expectErrorMatches(e -> e instanceof Failure f && f.status() == 502
                            && "model_insufficient_balance".equals(f.getMessage())).verify(Duration.ofSeconds(5));
            assertEquals("/v1/chat/completions", path.get());
            assertEquals("rejected", phase.get());
            assertNull(auth.get());
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void distinguishesUpstreamFailuresFromClientJwtAndQuotaRejections() {
        assertEquals("model_auth_failed", ModelBackend.providerError(401).getMessage());
        assertEquals(502, ModelBackend.providerError(403).status());
        assertEquals("model_request_rejected", ModelBackend.providerError(422).getMessage());
        assertEquals("model_rate_limited", ModelBackend.providerError(429).getMessage());
        assertEquals(503, ModelBackend.providerError(429).status());
        assertEquals("model_unavailable", ModelBackend.providerError(500).getMessage());
    }
}
