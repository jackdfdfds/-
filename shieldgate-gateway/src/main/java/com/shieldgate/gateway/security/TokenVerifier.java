package com.shieldgate.gateway.security;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;

import com.shieldgate.gateway.chat.Failure;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

@Component
public final class TokenVerifier {
    private final NimbusJwtDecoder decoder;

    public TokenVerifier(@Value("${shieldgate.jwt-secret:}") String secret,
                         @Value("${shieldgate.mcp-secret:}") String toolSecret,
                         @Value("${shieldgate.guard-secret:}") String guardSecret) {
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if ((!secret.isEmpty() && (key.length < 32 || secret.equals(toolSecret)))
                || (!guardSecret.isEmpty() && (guardSecret.equals(secret) || guardSecret.equals(toolSecret)))) {
            throw new IllegalArgumentException("Use distinct signing keys of at least 32 bytes");
        }
        decoder = secret.isEmpty() ? null : NimbusJwtDecoder
                .withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
    }

    public Caller verify(HttpHeaders headers) {
        if (decoder == null) {
            throw new Failure(503, "authentication_unconfigured");
        }
        try {
            var auth = headers.get(HttpHeaders.AUTHORIZATION);
            if (auth == null || auth.size() != 1 || !auth.getFirst().startsWith("Bearer ")) {
                throw invalid();
            }
            Jwt jwt = decoder.decode(auth.getFirst().substring(7));
            Instant now = Instant.now();
            if (!"https://auth.shieldgate.local".equals(jwt.getClaimAsString("iss"))
                    || jwt.getAudience() == null || !jwt.getAudience().contains("shieldgate-chat")
                    || jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(now)
                    || (jwt.getNotBefore() != null && jwt.getNotBefore().isAfter(now))) {
                throw invalid();
            }
            String role = claim(jwt, "role");
            String lane = claim(jwt, "lane");
            if (!Set.of("chat", "reader", "manager").contains(role)
                    || !Set.of("public", "internal-read").contains(lane)
                    || ("internal-read".equals(lane) && !"chat".equals(role))) {
                throw invalid();
            }
            return new Caller(claim(jwt, "sub"), claim(jwt, "tenant"), claim(jwt, "dept"),
                    role, "internal-read".equals(lane));
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static String claim(Jwt jwt, String name) {
        if (jwt.getClaims().get(name) instanceof String value && value.matches("[A-Za-z0-9_-]{1,64}")) {
            return value;
        }
        throw invalid();
    }

    private static Failure invalid() {
        return new Failure(401, "invalid_token");
    }
}
