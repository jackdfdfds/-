package com.shieldgate.gateway.privacy;

import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.shieldgate.gateway.chat.Failure;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PseudonymsTest {
    private static final String PHONE = "13800138000";

    @Test
    void masksRecognizedValuesOnlyAndReusesAliasesLocally() {
        var lookup = new Pseudonyms();
        var alias = lookup.mask(PHONE);
        assertEquals(alias + "/" + alias, lookup.mask(PHONE + "/" + PHONE));
        String text = "全角１３８００１３８０００ 身份证11010519491231002X 邮箱alex+1@example.test";
        String masked = lookup.mask(text);
        assertFalse(masked.contains("alex"));
        assertFalse(masked.contains("1949"));
        assertFalse(masked.contains("１３８"));
        assertEquals(text, lookup.accept(masked));
        assertEquals("全角[REDACTED] 身份证[REDACTED] 邮箱[REDACTED]", Pseudonyms.redact(text));
    }

    @Test
    void everyCutRestoresOneCompleteMarkerAndEmitsOrdinaryTextImmediately() {
        var lookup = new Pseudonyms();
        String token = lookup.mask(PHONE);
        for (int i = 1; i < token.length(); i++) {
            assertEquals("前", lookup.accept("前" + token.substring(0, i)));
            assertEquals("", lookup.accept(""));
            assertEquals(PHONE + "后", lookup.accept(token.substring(i) + "后"));
            assertEquals("", lookup.finish());
        }
    }

    @Test
    void ambiguousPrefixesAdjacentAndTruncatedMarkersAgreeWithWholeTextFor1000Partitions() {
        var lookup = new Pseudonyms();
        String token = lookup.mask(PHONE);
        String other = lookup.mask("x@example.test");
        String input = "😃错[[S[" + token + token + other + "[[SG-forged]]" + token.substring(0, 20);
        String expected = input.replace(token, PHONE).replace(other, "x@example.test");
        var random = new Random(2026);
        for (int i = 0; i < 1000; i++) {
            var output = new StringBuilder();
            for (int start = 0; start < input.length();) {
                int end = Math.min(input.length(), start + random.nextInt(12) + 1);
                output.append(lookup.accept(input.substring(start, end)));
                start = end;
            }
            assertEquals(expected, output.append(lookup.finish()).toString());
        }
    }

    @Test
    void concurrentDictionariesDoNotTrustEachOthersMarkers() {
        var a = new Pseudonyms();
        var b = new Pseudonyms();
        String first = a.mask(PHONE);
        String second = b.mask(PHONE);
        assertNotEquals(first, second);
        assertEquals("", a.accept(first.substring(0, 10)));
        assertEquals(first, b.accept(first));
        assertEquals(PHONE, a.accept(first.substring(10)));
        assertEquals(second, a.accept(second));
    }

    @Test
    void capsDictionarySize() {
        String many = IntStream.range(0, 65).mapToObj(i -> "p" + i + "@example.test")
                .collect(Collectors.joining(" "));
        assertEquals(413, assertThrows(Failure.class, () -> new Pseudonyms().mask(many)).status());
    }
}
