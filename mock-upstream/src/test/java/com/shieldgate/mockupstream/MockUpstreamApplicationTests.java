package com.shieldgate.mockupstream;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.reactor.netty.NettyWebServer;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.http.MediaType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MockUpstreamApplicationTests {

    private static ReactiveWebServerApplicationContext context;

    @BeforeAll
    static void startServer() {
        context = assertInstanceOf(ReactiveWebServerApplicationContext.class,
                SpringApplication.run(MockUpstreamApplication.class, "--server.port=0", "--server.address=127.0.0.1"));
    }

    @AfterAll
    static void stopServer() {
        context.close();
    }

    @Test
    void startsReactiveServerWithNetty() {
        var server = assertInstanceOf(NettyWebServer.class, context.getWebServer());
        assertTrue(server.getPort() > 0);
    }

    @Test
    @Timeout(15)
    void streamsSixChatEventsAndCompletes() throws Exception {
        var uri = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/mock/chat");
        var request = HttpRequest.newBuilder(uri).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofLines());
            try (var body = response.body()) {
                assertEquals(200, response.statusCode());
                var contentType = response.headers().firstValue("Content-Type").orElseThrow();
                assertTrue(MediaType.TEXT_EVENT_STREAM.isCompatibleWith(MediaType.parseMediaType(contentType)));

                var lines = body.iterator();
                long previous = 0;
                for (String part : List.of("你好", "我是", "ShieldGate", "模拟", "大模型", "助手")) {
                    assertEquals("data:" + part, lines.next());
                    assertEquals("", lines.next());
                    long now = System.nanoTime();
                    if (previous != 0) {
                        long gap = TimeUnit.NANOSECONDS.toMillis(now - previous);
                        assertTrue(gap >= 250 && gap <= 1500, "Unexpected SSE interval: " + gap + " ms");
                    }
                    previous = now;
                }
                assertFalse(lines.hasNext());
            }
        }
    }
}
