package dev.stargenesis.api;

import dev.stargenesis.api.design.DesignId;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class DesignIdValidationTest {
    // Frozen interchange grammar; independent of the production character scanner.
    private static final Pattern FORMAT = Pattern.compile("[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}");

    @Test void everyUtf16CodeUnitObeysItsNamespaceAndPathPosition() {
        for (int code = 0; code <= Character.MAX_VALUE; code++) {
            char value = (char) code;
            check(value + ":b");
            check("a" + value + ":b");
            check("a:" + value);
            check("a:b" + value + "z");
            check("a:b" + value);
            check("a:b." + value + "z");
        }
    }

    @Test void lengthAndPathBoundariesKeepTheOriginalGrammar() {
        for (int namespace : new int[] {0, 1, 2, 31, 32, 33, 95, 128})
            for (int path : new int[] {0, 1, 2, 94, 95, 96, 128})
                check("a".repeat(namespace) + ":" + "b".repeat(path));
        for (String value : new String[] {"", ":", "a", "a:b", "a:0", "a:b.", "a:b//c", "a:b./c",
                "a:b/", "a:b..c", "a:b/../c", "a:b:c", "a:.b", "a:/b", "a:_b", "a:-b"}) check(value);
        var failure = assertThrows(NullPointerException.class, () -> new DesignId(null));
        assertEquals("value", failure.getMessage());
    }

    @Test void mixedAndMutatedIdentifiersMatchTheInterchangeGrammar() {
        var random = new Random(0x53474944L);
        String alphabet = "abcxyz019_-./:AZ \n\u0000\u754c\ud800\udfff";
        String boundary = "a".repeat(32) + ":" + "b".repeat(95);
        for (int sample = 0; sample < 10_000; sample++) {
            var text = new StringBuilder();
            for (int length = random.nextInt(140); length > 0; length--)
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            check(text.toString());
            var mutation = new StringBuilder(boundary);
            mutation.setCharAt(random.nextInt(mutation.length()), alphabet.charAt(random.nextInt(alphabet.length())));
            check(mutation.toString());
        }
    }

    private static void check(String value) {
        boolean valid = value.length() <= 128 && FORMAT.matcher(value).matches()
                && !value.contains("..") && !value.endsWith("/");
        if (valid) {
            assertSame(value, new DesignId(value).value());
        } else {
            var failure = assertThrows(IllegalArgumentException.class, () -> new DesignId(value));
            assertEquals("Invalid design ID", failure.getMessage());
        }
    }
}
