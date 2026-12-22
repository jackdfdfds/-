package com.shieldgate.gateway.privacy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.shieldgate.gateway.chat.Failure;

/** Request-scoped dictionary. Never put this object or its contents in logs. */
public final class Pseudonyms {
    private static final String LABEL_END = "\\h*+(?:[是为]\\h*+)?(?:[:：=＝]\\h*+)?";
    private static final Pattern NEEDS_VIEW = Pattern.compile("[\\p{Cf}！-～　\\x{a0}]");
    private static final Pattern KEY = Pattern.compile("(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{20,}", Pattern.CASE_INSENSITIVE);
    // After 13 digits an entire new group may instead be a date or an amount.
    // Keep explicit units outside the value. Otherwise prefer the longest complete
    // space-separated group (e.g. the last three digits of a 19-digit card).
    private static final String CARD = String.join("|",
            "\\d(?:-?\\d){12,18}(?!-?\\d)",
            "\\d(?:[ -]?\\d){12,18}?(?= \\d++(?:\\.\\d++)?\\h*+(?:元|年|月|日|块|圆))",
            "\\d(?:[ -]?\\d){12,18}(?!\\d)");
    // Each alternative captures only the value. Keep the label and original typography intact.
    private static final Pattern PII = Pattern.compile(String.join("|",
            "(?<![\\w.+%-])([\\w.+%-]{1,64}@[\\w.-]{1,190}\\.[A-Za-z]{2,24})(?![\\w.-])",
            "(?<!\\d)(\\d{17}[0-9X]|(?:(?:\\+?86|0086)[ -]?)?1[3-9]\\d(?:[ -]?\\d{4}){2}|0\\d{2,3}[ -]\\d{7,8})(?!\\d)",
            "(?<!\\w)qq\\h*+(?:号码?|账号|帐号)?" + LABEL_END
                    + "(\\d{5,12})(?![\\w@+%-]|\\.[\\w])",
            "(?:微信|(?<!\\w)wechat)\\h*+(?:号码?|账号|帐号|id)?" + LABEL_END
                    + "([a-z][a-z0-9_-]{5,19})(?![\\w@+%-]|\\.[\\w])",
            "(?:银行|信用|储蓄|借记)卡(?:号码?)?" + LABEL_END
                    + "(" + CARD + ")",
            "(" + KEY.pattern() + ")"
    ), Pattern.CASE_INSENSITIVE);
    private final Map<String, String> originals = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final Set<String> prefixes = new HashSet<>();
    private final StringBuilder pending = new StringBuilder();

    public String mask(String text) {
        return replaceValues(text, value -> aliases.computeIfAbsent(value, this::register));
    }

    /** Tool records are never added to the caller's reversible dictionary. */
    public static String redact(String text) {
        return replaceValues(text, value -> "[REDACTED]");
    }

    private static String replaceValues(String text, UnaryOperator<String> replacement) {
        // Only normalize a view. A match points back into the untouched UTF-16 input,
        // including format controls inside the value. Unrelated typography is preserved.
        int[] source = null;
        CharSequence view = text;
        if (NEEDS_VIEW.matcher(text).find()) {
            source = new int[text.length()];
            var clean = new StringBuilder(text.length());
            for (int i = 0; i < text.length();) {
                int cp = text.codePointAt(i);
                int width = Character.charCount(cp);
                if (Character.getType(cp) != Character.FORMAT) {
                    source[clean.length()] = i;
                    if (width == 2) source[clean.length() + 1] = i + 1;
                    if (cp >= 0xff01 && cp <= 0xff5e) cp -= 0xfee0;
                    if (cp == 0x3000 || cp == 0xa0) cp = ' ';
                    clean.appendCodePoint(cp);
                }
                i += width;
            }
            view = clean;
        }
        Matcher matches = PII.matcher(view);
        StringBuilder result = new StringBuilder();
        int offset = 0;
        while (matches.find()) {
            int group = 1;
            while (matches.start(group) == -1) group++;
            int start = source == null ? matches.start(group) : source[matches.start(group)];
            int end = source == null ? matches.end(group) : source[matches.end(group) - 1] + 1;
            result.append(text, offset, start);
            result.append(KEY.matcher(matches.group(group)).matches()
                    ? "[REDACTED]" : replacement.apply(text.substring(start, end)));
            offset = end;
        }
        return offset == 0 ? text : result.append(text, offset, text.length()).toString();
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
