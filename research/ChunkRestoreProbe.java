import java.util.*;

/**
 * Run with: java -Dfile.encoding=UTF-8 ChunkRestoreProbe.java
 * Input is already-decoded text from a single choice's delta.content.
 * These short, predictable markers are test fixtures only.
 */
public class ChunkRestoreProbe {
    static final Map<String, String> VALUES = Map.of("[PII_1]", "林同学", "[PII_2]", "实验室");

    // Each instance belongs to one ordered stream. Only hold a possible marker prefix.
    static final class Restorer {
        final Map<String, String> values;
        final Set<String> prefixes = new HashSet<>();
        final StringBuilder pending = new StringBuilder();
        int peakCarry;

        Restorer(Map<String, String> values) {
            this.values = Map.copyOf(values);
            for (String key : values.keySet()) {
                if (key.isEmpty()) throw new IllegalArgumentException("Empty marker");
                for (int i = 1; i < key.length(); i++) prefixes.add(key.substring(0, i));
            }
            if (!Collections.disjoint(prefixes, values.keySet()))
                throw new IllegalArgumentException("A complete marker cannot prefix another marker");
        }

        String accept(String delta) {
            var out = new StringBuilder();
            for (int i = 0; i < delta.length(); i++) {
                pending.append(delta.charAt(i));
                while (pending.length() > 0) {
                    String candidate = pending.toString();
                    String replacement = values.get(candidate);
                    if (replacement != null) {
                        out.append(replacement);
                        pending.setLength(0);
                    } else if (prefixes.contains(candidate)) {
                        break;
                    } else {
                        // A failed prefix can itself end in the start of the next marker.
                        out.append(pending.charAt(0));
                        pending.deleteCharAt(0);
                    }
                }
                peakCarry = Math.max(peakCarry, pending.length());
            }
            return out.toString();
        }

        String finish() {
            String tail = pending.toString();
            pending.setLength(0);
            return tail; // Normal end only. An incomplete synthetic marker stays literal.
        }
    }

    // Independent baseline for these fixtures. Neither replacement contains another marker.
    static String replace(String text) {
        return text.replace("[PII_1]", "林同学").replace("[PII_2]", "实验室");
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        String sample = "收件人[PII_1]，请确认";
        int failures = 0;
        for (int cut = 1; cut < sample.length(); cut++) {
            String naive = replace(sample.substring(0, cut)) + replace(sample.substring(cut));
            if (!naive.equals(replace(sample))) failures++;
        }
        System.out.printf("Single cut sample: %d of %d cuts fail per-delta replacement%n",
                failures, sample.length() - 1);

        // Exhaustive partitions of short BMP-only strings. A set bit marks a cut after position i.
        var inputs = List.of(sample, "[PII_1][PII_2]", "[PII_1][PII_1]", "[PI[PII_1]",
                "[PII_9]", "[PII_", "普通中文", "[PII_9][PII_1]");
        int runs = 0, peak = 0;
        for (String input : inputs) {
            String expected = replace(input);
            for (int cuts = 0; cuts < (1 << (input.length() - 1)); cuts++) {
                var restorer = new Restorer(VALUES);
                var output = new StringBuilder();
                int start = 0;
                for (int i = 0; i < input.length(); i++) {
                    if (i == input.length() - 1 || (cuts & (1 << i)) != 0) {
                        output.append(restorer.accept(input.substring(start, i + 1)));
                        start = i + 1;
                    }
                }
                output.append(restorer.finish());
                check(expected.contentEquals(output), "Mismatch on " + input + " mask=" + cuts);
                peak = Math.max(peak, restorer.peakCarry);
                runs++;
            }
        }
        check(peak <= 6, "More than a proper prefix retained");
        System.out.printf("Incremental vs whole text: %d fixtures, %d partitions, 0 mismatches, "
                + "max carried chars=%d%n", inputs.size(), runs, peak);

        var first = new Restorer(VALUES);
        var second = new Restorer(Map.of("[PII_1]", "另一位"));
        check(first.accept("收件人[PI").equals("收件人"), "Plain text was delayed");
        check(second.accept("[PII").isEmpty(), "Partial marker exposed");
        check(first.accept("").isEmpty(), "Empty delta changed output");
        check(first.accept("I_1]").equals("林同学"), "Wrong first mapping");
        check(second.accept("_1]").equals("另一位"), "Wrong second mapping");
        System.out.println("Early emission, empty delta and interleaved request checks passed");
    }
}
