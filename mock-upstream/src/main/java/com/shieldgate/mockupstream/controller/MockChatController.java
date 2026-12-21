package com.shieldgate.mockupstream.controller;

import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
public class MockChatController {

    @GetMapping(value = "/mock/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat() {
        return Flux.just("你好", "我是", "ShieldGate", "模拟", "大模型", "助手")
                .delayElements(Duration.ofMillis(500));
    }
}
