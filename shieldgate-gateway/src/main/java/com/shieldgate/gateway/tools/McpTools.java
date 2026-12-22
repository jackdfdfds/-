package com.shieldgate.gateway.tools;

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
import com.shieldgate.gateway.security.PromptGuard;
import com.shieldgate.gateway.security.SigningKeys;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/** Stateless Streamable HTTP transport. The contract is pinned to two local tools. */
@Service
public final class McpTools {
    private static final String VERSION = "2025-11-25";
    private static final Map<String, Map<String, Object>> DEFINITIONS = Map.of(
            ToolPolicy.READ.name(), describe(ToolPolicy.READ), ToolPolicy.EXPORT.name(), describe(ToolPolicy.EXPORT));

    private static Map<String, Object> describe(ToolDefinition tool) {
        return Map.of("type", "function", "function", Map.of("name", tool.name(),
                "description", tool.description(), "parameters", Json.MAPPER.readTree(tool.inputSchema())));
    }
    private final byte[] key;
    private final WebClient client;
    private final MeterRegistry metrics;
    private final PromptGuard guard;

    public McpTools(@Value("${shieldgate.mcp-url:http://127.0.0.1:18083}") String url,
                    @Value("${shieldgate.mcp-secret:}") String secret, MeterRegistry metrics, PromptGuard guard) {
        this.key = SigningKeys.optional(secret);
        this.client = WebClient.builder().baseUrl(url)
                .codecs(config -> config.defaultCodecs().maxInMemorySize(16384)).build();
        this.metrics = metrics;
        this.guard = guard;
    }

    public List<Map<String, Object>> definitions(Caller caller) {
        if (key.length < 32) return List.of();
        return ToolPolicy.visible(caller).stream().map(tool -> DEFINITIONS.get(tool.name())).toList();
    }

    public Mono<String> prepare(Caller caller, String name, String arguments) {
        try {
            if (key.length == 0) throw Failure.denied();
            var definition = ToolPolicy.visible(caller).stream().filter(t -> t.name().equals(name))
                    .findFirst().orElseThrow(Failure::denied);
            var tool = new AuthorizedTool(definition, (input, context) -> invoke(caller, definition, input));
            return tool.prepare(arguments, new ToolContext(Map.of("caller", caller)))
                    // Only a redacted result that passes review may be used in the next prompt.
                    .flatMap(result -> guard.check(result, false).thenReturn(result))
                    .onErrorMap(e -> !(e instanceof Failure), e -> unavailable())
                    .doOnError(e -> count(failureResult(e)))
                    .doOnSuccess(r -> count("success"));
        } catch (Failure denied) {
            count("denied");
            throw denied;
        }
    }

    /** Use the same low-cardinality outcomes for the audit record and the tool counter. */
    public static String failureResult(Throwable error) {
        if (!(error instanceof Failure failure)) return "failed";
        return switch (failure.getMessage()) {
            case "tool_denied" -> "denied";
            case "prompt_rejected", "prompt_too_long", "invalid_request" -> "blocked";
            case "guard_unavailable" -> "guard_failed";
            default -> "failed";
        };
    }

    private static Failure unavailable() { return new Failure(502, "tool_unavailable"); }

    private void count(String result) {
        metrics.counter("shieldgate.tool", "result", result).increment();
    }

    private Mono<String> invoke(Caller caller, ToolDefinition definition, String input) {
        String token = credential(caller, definition.name());
        return rpc(token, 1, "initialize", Map.of(
                "protocolVersion", VERSION, "capabilities", Map.of(),
                "clientInfo", Map.of("name", "shieldgate", "version", "1")))
                .flatMap(hello -> {
                    if (!VERSION.equals(hello.path("protocolVersion").asString(""))
                            || !hello.path("capabilities").path("tools").isObject()) return Mono.error(unavailable());
                    return request(token, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                            .toBodilessEntity().timeout(Duration.ofSeconds(2))
                            .flatMap(ack -> ack.getStatusCode().value() == 202
                                    ? rpc(token, 2, "tools/call", Map.of("name", definition.name(),
                                            "arguments", Json.MAPPER.readTree(input)))
                                    : Mono.error(unavailable()));
                }).map(result -> {
                    var content = result.path("content");
                    if (result.path("isError").asBoolean(false) || !content.isArray() || content.size() != 1
                            || !"text".equals(content.path(0).path("type").asString(""))
                            || !content.path(0).path("text").isString()) throw unavailable();
                    return content.path(0).path("text").asString();
                });
    }

    private Mono<JsonNode> rpc(String token, int id, String method, Object params) {
        return request(token, Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params))
                .bodyToMono(byte[].class).timeout(Duration.ofSeconds(2))
                .map(bytes -> Json.MAPPER.readTree(bytes))
                .filter(response -> "2.0".equals(response.path("jsonrpc").asString(""))
                        && response.path("id").isInt() && response.path("id").asInt() == id
                        && !response.has("error") && response.path("result").isObject())
                .map(response -> response.path("result"))
                .switchIfEmpty(Mono.error(unavailable()));
    }

    private WebClient.ResponseSpec request(String token, Object body) {
        return client.post().uri("/mcp").headers(h -> h.setBearerAuth(token))
                .header("MCP-Protocol-Version", VERSION)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body).retrieve()
                .onStatus(s -> s.value() == 401 || s.value() == 403, r -> Mono.just(Failure.denied()))
                .onStatus(s -> !s.is2xxSuccessful(), r -> Mono.just(unavailable()));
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
