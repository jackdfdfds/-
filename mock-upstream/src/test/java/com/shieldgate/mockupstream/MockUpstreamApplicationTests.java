package com.shieldgate.mockupstream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.reactor.netty.NettyWebServer;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MockUpstreamApplicationTests {

    @Test
    void startsReactiveServerWithNetty() {
        try (var context = SpringApplication.run(MockUpstreamApplication.class, "--server.port=0")) {
            var reactive = assertInstanceOf(ReactiveWebServerApplicationContext.class, context);
            var server = assertInstanceOf(NettyWebServer.class, reactive.getWebServer());
            assertTrue(server.getPort() > 0);
        }
    }
}
