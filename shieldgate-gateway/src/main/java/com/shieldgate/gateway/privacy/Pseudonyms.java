package com.shieldgate.gateway.privacy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.shieldgate.gateway.chat.Failure;

/** Request-scoped dictionary. Never put this object or its contents in logs. */
public final class Pseudonyms {
    private static final Pattern PII = Pattern.compile(
            "(?<![\\w.+%-])[\\w.+%-]{1,64}@[\\w.-]{1,190}\\.[A-Za-z]{2,24}(?![\\w.-])"
            + "|(?<![0-9０-９])(?:[0-9０-９]{17}[0-9０-９XxＸｘ]|[1１][3-9３-９][0-9０-９]{9})(?![0-9０-９])");
    private final Map<String, String> originals = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final Set<String> prefixes = new HashSet<>();
    private final StringBuilder pending = new StringBuilder();

    public String mask(String text) {
        return PII.matcher(text).replaceAll(match ->
                aliases.computeIfAbsent(match.group(), this::register));
    }

    /** Tool records are never added to the caller's reversible dictionary. */
    public static String redact(String text) {
        return PII.matcher(text).replaceAll("[REDACTED]");
    }

    private String register(String original) {
        if (originals.size() >= 64) {
            throw new Failure(413, "too_many_identifiers");
        }
        String token = "[[SG-" + UUID.randomUUID().toString().replace("-", "") + "]]";
        originals.put(token, original);
        for (int i = 1; i < token.length(); i++) {
            prefixes.add(token.substring(0, i));
        }
        return token;
    }

    public String accept(String chunk) {
        if (originals.isEmpty() || (pending.isEmpty() && !chunk.contains("["))) {
            return chunk;
        }
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < chunk.length(); i++) {
            char next = chunk.charAt(i);
            if (pending.isEmpty() && next != '[') {
                output.append(next);
                continue;
            }
            pending.append(next);
            // On mismatch, keep checking the suffix. It may already start the next valid token.
            while (!pending.isEmpty()) {
                String candidate = pending.toString();
                String original = originals.get(candidate);
                if (original != null) {
                    output.append(original);
                    pending.setLength(0);
                    break;
                }
                if (prefixes.contains(candidate)) {
                    break;
                }
                output.append(pending.charAt(0));
                pending.deleteCharAt(0);
            }
        }
        return output.toString();
    }

    public String finish() {
        String suffix = pending.toString();
        pending.setLength(0);
        return suffix;
    }
}
