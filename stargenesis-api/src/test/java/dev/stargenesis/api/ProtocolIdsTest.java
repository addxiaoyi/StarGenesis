package dev.stargenesis.api;

import dev.stargenesis.api.design.ProtocolIds;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolIdsTest {
    private static final Pattern LEGACY = Pattern.compile("[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}");

    @Test void everyUtf16UnitMatchesTheLegacyEnvelopeGrammarAtEveryPosition() {
        for (int code = 0; code <= Character.MAX_VALUE; code++) {
            char value = (char) code;
            check(value + ":b");
            check("a" + value + ":b");
            check("a:" + value);
            check("a:b" + value + "z");
            check("a:b" + value);
        }
    }

    @Test void namespacePathAndEncodedLimitsApplyTogetherWithoutChangingPathSyntax() {
        assertFalse(ProtocolIds.isValid(null));
        for (int namespace = 0; namespace <= 34; namespace++)
            for (int path = 0; path <= 97; path++)
                check("a".repeat(namespace) + ":" + "b".repeat(path));
        for (String value : new String[] {"", ":", "a", "a:0", "a:b.", "a:b//c", "a:b./c", "a:b/",
                "a:b..c", "a:b/../c", "a:b:c", "a:.b", "a:/b", "a:_b", "a:-b"}) check(value);
        assertTrue(ProtocolIds.isValid("a:b../"));
        assertTrue(ProtocolIds.isValid("a".repeat(31) + ":" + "b".repeat(95)));
        assertTrue(ProtocolIds.isValid("a".repeat(32) + ":" + "b".repeat(94)));
        assertFalse(ProtocolIds.isValid("a".repeat(32) + ":" + "b".repeat(95)));
    }

    @Test void mixedAndMutatedIdentifiersKeepTheBoundedLegacyContract() {
        var random = new Random(0x53475049L);
        String alphabet = "abcxyz019_-./:AZ \n\u0000\u754c\ud800\udfff";
        String boundary = "a".repeat(32) + ":" + "b".repeat(94);
        for (int sample = 0; sample < 10_000; sample++) {
            var value = new StringBuilder();
            for (int length = random.nextInt(140); length > 0; length--)
                value.append(alphabet.charAt(random.nextInt(alphabet.length())));
            check(value.toString());
            var mutation = new StringBuilder(boundary);
            mutation.setCharAt(random.nextInt(mutation.length()), alphabet.charAt(random.nextInt(alphabet.length())));
            check(mutation.toString());
        }
    }

    private static void check(String value) {
        assertEquals(value.length() <= 127 && LEGACY.matcher(value).matches(), ProtocolIds.isValid(value), value);
    }
}
