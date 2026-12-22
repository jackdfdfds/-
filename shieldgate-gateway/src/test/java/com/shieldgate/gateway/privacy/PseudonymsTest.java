package com.shieldgate.gateway.privacy;

import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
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
    void masksOnlyLabeledContactAndCardValuesAndPreservesTheLabels() {
        for (var example : List.of(
                List.of("我的qq是", "7654321"), List.of("QQ 号：", "7654321"),
                List.of("ＱＱ号码为 ", "７６５４３２１"), List.of("微信号是", "test_user"),
                List.of("WeChat: ", "wx-test_2"), List.of("银行卡号：", "0000 0000 0000 0001"),
                List.of("信用卡号=", "0000-0000-0000-0002"))) {
            String label = example.get(0);
            String raw = label + example.get(1) + "，请复述";
            var lookup = new Pseudonyms();
            String upstream = lookup.mask(raw);
            assertTrue(upstream.startsWith(label + "[[SG-"), label);
            assertFalse(upstream.contains(example.get(1)));
            assertEquals(label + "[REDACTED]，请复述", Pseudonyms.redact(raw));
            var visible = new StringBuilder();
            upstream.chars().forEach(c -> visible.append(lookup.accept(String.valueOf((char) c))));
            assertEquals(raw, visible.append(lookup.finish()).toString());
        }
    }

    @Test
    void cardEndsBeforeIndependentYearsAndAmountsInBothDirections() {
        String label = "银行卡号：";
        var lookup = new Pseudonyms();
        for (var sample : List.of(
                List.of("6222021234567890", " 2026年到期"),
                List.of("6222 0212 3456 7890", " 1000元"),
                List.of("6222021234567890", " 100元"),
                List.of("6222 0212 3456 7890", " 9.99 元"),
                List.of("6222-0212-3456-7890", " 123"),
                List.of("6222 0212 3456 7890", "，2026年到期"),
                List.of("００００　００００　００００　０００１", "　９９元"),
                List.of("0000 0000 0000 0000 123", " 2026年"),
                List.of("0000-0000-0000-0000-12", " 100元"),
                List.of("0000 0000 0000 1", " 100元"),
                List.of("00000000\u200b00000000001", " 20261231"),
                List.of("0000000000001", " 2026年"))) {
            String card = sample.get(0);
            String suffix = sample.get(1);
            String raw = label + card + suffix;
            assertEquals(label + "[REDACTED]" + suffix, Pseudonyms.redact(raw));
            String masked = lookup.mask(raw);
            assertTrue(masked.matches(label + "\\[\\[SG-[0-9a-f]{32}]]" + Pattern.quote(suffix)));
            assertEquals(lookup.mask(label + card) + suffix, masked);
            assertEquals(raw, lookup.accept(masked.substring(0, 12)) + lookup.accept(masked.substring(12))
                    + lookup.finish());
        }
    }

    @Test
    void contextDoesNotMaskUnrelatedNumbersOrBreakExistingIdentifiers() {
        var lookup = new Pseudonyms();
        String ordinary = "订单号 7654321，销售额 7654321 元，SG-1001，版本号 2.0，QQ音乐，微信支付 123456";
        assertEquals(ordinary, lookup.mask(ordinary));
        assertEquals(ordinary, Pseudonyms.redact(ordinary));
        String mixed = "QQ: 7654321，qq号是7654321；订单号 7654321，邮箱 7654321@qq.com";
        String masked = lookup.mask(mixed);
        String alias = masked.substring(4, masked.indexOf('，'));
        assertTrue(alias.startsWith("[[SG-"));
        assertTrue(masked.contains("qq号是" + alias + "；订单号 7654321"));
        assertFalse(masked.contains("@qq.com"));
        assertEquals(mixed, lookup.accept(masked));
        assertEquals("QQ: [REDACTED]", Pseudonyms.redact("QQ: 7654321@qq.com"));
    }

    @Test
    void exactSpansSurviveFormattingAndZeroWidthCharacters() {
        for (String value : List.of("+86 13800138000", "138-0013-8000", "138 0013 8000", "010-12345678",
                "１３８　００１３　８０００", "138\u200b00138000", "x\u200D@example.org", "00000\u2060000000000000X")) {
            var lookup = new Pseudonyms();
            String raw = "😃［非敏感］" + value + "，好";
            String masked = lookup.mask(raw);
            assertTrue(masked.matches("😃［非敏感］\\[\\[SG-[0-9a-f]{32}]]，好"), value);
            assertEquals(raw, lookup.accept(masked));
            assertEquals("😃［非敏感］[REDACTED]，好", Pseudonyms.redact(raw));
        }
        String key = "sk-" + "fixture".repeat(5);
        assertEquals("凭证 [REDACTED]", new Pseudonyms().mask("凭证 " + key));
        assertEquals("凭证 [REDACTED]", Pseudonyms.redact("凭证 " + key));
        assertEquals("", PrivacyAdvisor.text(null));
        assertEquals("", PrivacyAdvisor.text(new org.springframework.ai.chat.model.ChatResponse(List.of())));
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
