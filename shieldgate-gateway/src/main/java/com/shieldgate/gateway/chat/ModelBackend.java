package com.shieldgate.gateway.chat;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;

/** Provider configuration is selected at startup, never by the incoming chat body. */
@Component
final class ModelBackend {
    private static final Set<String> DEEPSEEK_MODELS = Set.of("deepseek-flash", "deepseek-v4-pro");
    private final boolean deepSeek;
    private final WebClient client;
    private final String model;
    private final String path;

    ModelBackend(@Value("${shieldgate.provider:compatible}") String provider,
                 @Value("${shieldgate.model:}") String configuredModel,
                 @Value("${shieldgate.model-url:http://127.0.0.1:18081}") String compatibleUrl,
                 @Value("${shieldgate.model-key:}") String compatibleKey,
                 @Value("${DEEPSEEK_API_KEY:}") String deepSeekKey) {
        String base;
        String key;
        switch (provider) {
            case "deepseek" -> {
                deepSeek = true;
                // Never send DEEPSEEK_API_KEY to a configurable URL or a local mock.
                base = "https://api.deepseek.com";
                path = "/chat/completions";
                model = configuredModel.isBlank() ? "deepseek-flash" : configuredModel;
                if (!DEEPSEEK_MODELS.contains(model)) throw new IllegalArgumentException("unknown DeepSeek model");
                key = deepSeekKey.strip();
                if (key.isEmpty()) throw new IllegalArgumentException("DEEPSEEK_API_KEY is required");
            }
            case "compatible" -> {
                deepSeek = false;
                base = compatibleUrl;
                path = "/v1/chat/completions";
                model = configuredModel.isBlank() ? "shieldgate-mock" : configuredModel;
                key = compatibleKey;
            }
            default -> throw new IllegalArgumentException("unknown model provider");
        }
        if (!model.matches("[a-zA-Z0-9_./:-]{1,128}")) throw new IllegalArgumentException("invalid model name");
        var builder = WebClient.builder().baseUrl(base)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(65536));
        if (!key.isBlank()) builder.defaultHeaders(h -> h.setBearerAuth(key));
        client = builder.build();
    }

    String model() { return model; }

    void configure(Map<String, Object> body) {
        body.put("model", model);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        if (deepSeek) {
            // Replay only text/tool messages; do not request or replay provider reasoning.
            body.put("thinking", Map.of("type", "disabled"));
        } else if (body.containsKey("tools")) {
            body.put("parallel_tool_calls", false);
        }
    }

    Flux<String> stream(String requestId, byte[] wire, Runnable writing, Runnable rejected) {
        return client.post().uri(path)
                // Called by the connector after it acquires a connection, before writing the request.
                .httpRequest(request -> writing.run())
                .header("X-Request-Id", requestId)
                .accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(wire).exchangeToFlux(reply -> {
                    if (!reply.statusCode().is2xxSuccessful()) {
                        int status = reply.statusCode().value();
                        if (status == 401 || status == 402 || status == 403 || status == 429) rejected.run();
                        return Flux.error(providerError(status));
                    }
                    if (reply.headers().contentType().filter(MediaType.TEXT_EVENT_STREAM::isCompatibleWith).isEmpty()) {
                        return Flux.error(Failure.upstream());
                    }
                    return reply.bodyToFlux(String.class);
                })
                .timeout(Duration.ofSeconds(deepSeek ? 60 : 20))
                .onErrorMap(java.util.concurrent.TimeoutException.class, e -> new Failure(504, "model_timeout"))
                .onErrorMap(WebClientRequestException.class, e -> new Failure(502, "model_connection_failed"));
    }

    // Do not echo provider error bodies, credentials, account details or prompt fragments.
    static Failure providerError(int status) {
        return switch (status) {
            case 400, 404, 422 -> new Failure(502, "model_request_rejected");
            case 401, 403 -> new Failure(502, "model_auth_failed");
            case 402 -> new Failure(502, "model_insufficient_balance");
            case 429 -> new Failure(503, "model_rate_limited");
            case 408, 504 -> new Failure(504, "model_timeout");
            default -> new Failure(502, "model_unavailable");
        };
    }
}
