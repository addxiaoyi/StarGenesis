package dev.stargenesis.design;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ChecksTokenTest {
    private static final Pattern TOKEN = Pattern.compile("[a-z][a-z0-9_:-]{0,63}");

    @Test void everyUtf16CodeUnitIsCheckedAtLeadingAndContinuationPositions() {
        for (int code = 0; code <= Character.MAX_VALUE; code++) {
            char value = (char) code;
            check(value + "");
            check("a" + value);
            check("a".repeat(63) + value);
        }
    }

    @Test void boundedTokensRetainNullLengthAndMixedCharacterRules() {
        check(null);
        for (int size = 0; size <= 66; size++) check("a".repeat(size));
        for (String value : new String[] {"a", "a:b-c_09", "a::b", "a:", "a/b", "a.b", "A", "0a", "a\n"}) check(value);
        var random = new Random(0x5347544fL);
        String alphabet = "abcxyz019_-./:AZ \n\u0000\u754c\ud800\udfff";
        for (int sample = 0; sample < 10_000; sample++) {
            var text = new StringBuilder();
            for (int length = random.nextInt(70); length > 0; length--)
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            check(text.toString());
        }
    }

    private static void check(String value) {
        if (value != null && TOKEN.matcher(value).matches()) {
            assertSame(value, Checks.token(value));
        } else {
            var failure = assertThrows(IllegalArgumentException.class, () -> Checks.token(value));
            assertEquals("Invalid bounded token", failure.getMessage());
        }
    }
}
