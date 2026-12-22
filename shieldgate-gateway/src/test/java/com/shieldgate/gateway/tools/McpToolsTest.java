package com.shieldgate.gateway.tools;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.security.Caller;
import com.shieldgate.gateway.security.PromptGuard;
import com.shieldgate.gateway.security.TokenVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;

class McpToolsTest {
    private static final Caller READER = new Caller("learner", "demo", "support", "reader", false);
    private static final String ARGS = "{\"id\":\"SG-1001\"}";
    private final PromptGuard guard = new PromptGuard("http://127.0.0.1:1", 200, "demo", .5, "",
            new SimpleMeterRegistry());

    private McpTools tools(String url, String key, SimpleMeterRegistry metrics) {
        return new McpTools(url, key, metrics, guard);
    }

    @Test
    void missingCredentialDisablesToolsAndWeakCredentialFailsFast() {
        var metrics = new SimpleMeterRegistry();
        assertTrue(tools("http://localhost", "", metrics).definitions(READER).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> tools("http://localhost", "short", metrics));
    }

    @Test
    void signingKeysRejectBlankOrEmbeddedWhitespaceWithoutSilentlyTrimming() {
        var metrics = new SimpleMeterRegistry();
        for (String key : new String[]{" ".repeat(32), "a".repeat(32) + " ", "a".repeat(16) + "\t" + "a".repeat(16),
                "b".repeat(20) + "\u00a0" + "c".repeat(20)}) {
            assertAll(
                    () -> assertThrows(IllegalArgumentException.class, () -> new TokenVerifier(key, "", "")),
                    () -> assertThrows(IllegalArgumentException.class, () -> tools("http://localhost", key, metrics))
            );
        }
        assertDoesNotThrow(() -> new TokenVerifier("", "", ""));
    }

    @Test
    void distinguishesDownstreamRefusalFromProtocolFailureAndDoesNotSendOnPrepare() {
        var calls = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((req, res) -> switch (calls.incrementAndGet()) {
                    case 1 -> res.status(403).send();
                    case 2 -> res.header("Content-Type", "application/json").sendString(Mono.just(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603}}"));
                    default -> res.status(500).send();
                }).bindNow();
        try {
            var metrics = new SimpleMeterRegistry();
            var tools = tools("http://127.0.0.1:" + server.port(), "fixture-".repeat(5), metrics);
            for (int status : new int[]{403, 502, 502}) {
                int before = calls.get();
                var result = tools.prepare(READER, "get_ticket", ARGS);
                assertEquals(before, calls.get());
                StepVerifier.create(result).expectErrorMatches(e -> e instanceof Failure f && f.status() == status
                        && (status == 403 ? "tool_denied" : "tool_unavailable").equals(f.getMessage()))
                        .verify(Duration.ofSeconds(4));
            }
            assertEquals(1, metrics.get("shieldgate.tool").tag("result", "denied").counter().count());
            assertEquals(2, metrics.get("shieldgate.tool").tag("result", "failed").counter().count());
        } finally {
            server.disposeNow();
        }
    }
}
