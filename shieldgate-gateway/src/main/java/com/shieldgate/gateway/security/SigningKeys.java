package com.shieldgate.gateway.security;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Shared validation for the optional JWT and MCP signing keys. Never trim credentials. */
public final class SigningKeys {
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\p{javaWhitespace}]", Pattern.UNICODE_CHARACTER_CLASS);

    private SigningKeys() {}

    public static byte[] optional(String secret) {
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if (key.length > 0 && (key.length < 32 || WHITESPACE.matcher(secret).find())) {
            throw new IllegalArgumentException("Signing keys require at least 32 bytes and no whitespace");
        }
        return key;
    }
}
