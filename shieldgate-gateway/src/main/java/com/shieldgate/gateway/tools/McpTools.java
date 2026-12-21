package com.shieldgate.gateway.tools;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.shieldgate.gateway.chat.Failure;
import com.shieldgate.gateway.chat.Json;
import com.shieldgate.gateway.security.Caller;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/** Stateless Streamable HTTP transport. The contract is pinned to two local tools. */
@Service
public final class McpTools {
    private static final String VERSION = "2025-11-25";
    private final byte[] key;
    private final WebClient client;
    private final MeterRegistry metrics;

    public McpTools(@Value("${shieldgate.mcp-url:http://127.0.0.1:18083}") String url,
                    @Value("${shieldgate.mcp-secret:}") String secret, MeterRegistry metrics) {
        this.key = secret.getBytes(StandardCharsets.UTF_8);
        this.client = WebClient.builder().baseUrl(url)
                .codecs(config -> config.defaultCodecs().maxInMemorySize(16384)).build();
        this.metrics = metrics;
    }

    public List<Map<String, Object>> definitions(Caller caller) {
        if (key.length < 32) return List.of();
        return ToolPolicy.visible(caller).stream().map(tool -> Map.<String, Object>of(
                "type", "function", "function", Map.of("name", tool.name(),
                        "description", tool.description(), "parameters", Json.MAPPER.readTree(tool.inputSchema()))))
                .toList();
    }

    public Mono<String> run(Caller caller, String name, String arguments) {
        return Mono.fromCallable(() -> {
            if (key.length < 32) throw Failure.denied();
            var definition = ToolPolicy.visible(caller).stream().filter(t -> t.name().equals(name))
                    .findFirst().orElseThrow(Failure::denied);
            var tool = new AuthorizedTool(new RemoteCallback(definition));
            return tool.call(arguments, new ToolContext(Map.of("caller", caller)));
        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(e -> !(e instanceof Failure), e -> new Failure(502, "tool_unavailable"))
                .doOnError(e -> count("denied_or_failed"))
                .doOnSuccess(r -> count("success"));
    }

    private void count(String result) {
        metrics.counter("shieldgate.tool", "result", result).increment();
    }

    private final class RemoteCallback implements ToolCallback {
        private final ToolDefinition definition;

        RemoteCallback(ToolDefinition definition) { this.definition = definition; }

        @Override public ToolDefinition getToolDefinition() { return definition; }
        @Override public String call(String input) { throw Failure.denied(); }

        @Override
        public String call(String input, ToolContext context) {
            Caller caller = (Caller) context.getContext().get("caller");
            String token = credential(caller, definition.name());
            JsonNode hello = rpc(token, 1, "initialize", Map.of(
                    "protocolVersion", VERSION, "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "shieldgate", "version", "1")));
            if (!VERSION.equals(hello.path("protocolVersion").asString(""))
                    || !hello.path("capabilities").has("tools")) throw Failure.denied();
            request(token, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                    .toBodilessEntity().block(Duration.ofSeconds(2));
            JsonNode result = rpc(token, 2, "tools/call",
                    Map.of("name", definition.name(), "arguments", Json.MAPPER.readTree(input)));
            var content = result.path("content");
            if (result.path("isError").asBoolean(false) || !content.isArray() || content.size() != 1
                    || !"text".equals(content.path(0).path("type").asString(""))
                    || !content.path(0).path("text").isString()) {
                throw Failure.denied();
            }
            return content.path(0).path("text").asString();
        }
    }

    private JsonNode rpc(String token, int id, String method, Object params) {
        var response = request(token, Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params))
                .bodyToMono(JsonNode.class).block(Duration.ofSeconds(2));
        if (response == null || !"2.0".equals(response.path("jsonrpc").asString(""))
                || response.path("id").asInt(-1) != id || response.has("error")
                || !response.path("result").isObject()) {
            throw Failure.denied();
        }
        return response.path("result");
    }

    private WebClient.ResponseSpec request(String token, Object body) {
        return client.post().uri("/mcp").headers(h -> h.setBearerAuth(token))
                .header("MCP-Protocol-Version", VERSION)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body).retrieve();
    }

    private String credential(Caller caller, String tool) {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer("https://gateway.shieldgate.local")
                .audience("shieldgate-mcp").subject(caller.subject())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(30)))
                .jwtID(UUID.randomUUID().toString()).claim("scope", tool)
                .claim("tenant", caller.tenant()).claim("dept", caller.department())
                .claim("role", caller.role()).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(new MACSigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw Failure.denied();
        }
    }
}
