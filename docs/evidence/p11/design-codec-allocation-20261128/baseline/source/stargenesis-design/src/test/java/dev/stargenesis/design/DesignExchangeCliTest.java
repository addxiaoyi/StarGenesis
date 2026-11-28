package dev.stargenesis.design;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class DesignExchangeCliTest {
    private static byte[] run(byte[] input, String... args) throws Exception {
        var output = new ByteArrayOutputStream();
        DesignExchangeCli.run(args, new ByteArrayInputStream(input), output);
        return output.toByteArray();
    }

    @Test void verifiesPublicJavaVectorsAgainstThePinnedAuthorAndFingerprint() throws Exception {
        try (var input = getClass().getResourceAsStream("/design-exchange-java-v1.json")) {
            var vectors = new ObjectMapper().readTree(input);
            assertEquals(6, vectors.size());
            for (var vector : vectors) {
                byte[] artifact = Base64.getDecoder().decode(vector.get("artifactBase64").asText());
                String author = vector.get("author").asText();
                String fingerprint = vector.get("keyFingerprint").asText();
                var verified = new ObjectMapper().readTree(run(artifact, "verify", author, fingerprint));
                assertTrue(verified.get("valid").asBoolean());
                assertEquals(author, verified.get("author").asText());
                assertEquals(DesignExchange.fingerprint(artifact), verified.get("artifactSha256").asText());
                assertThrows(SecurityException.class, () -> run(artifact, "verify", author, "0".repeat(64)));
                assertThrows(SecurityException.class, () -> run(artifact, "verify",
                        "00000000-0000-0000-0000-000000000099", fingerprint));
            }
        }
    }

    @Test void canonicalizationVerifiesExistingHashesAndSealingRequiresAnUnsignedDesign() throws Exception {
        byte[] example;
        try (var input = getClass().getResourceAsStream("/examples/blueprint.json")) { example = input.readAllBytes(); }
        byte[] canonical = run(example, "canonicalize");
        assertArrayEquals(canonical, run(canonical, "canonicalize"));
        assertThrows(IllegalArgumentException.class, () -> run(example, "seal"));
        String unsigned = new String(example, StandardCharsets.UTF_8)
                .replaceFirst("\"hash\":\\s*\"[0-9a-f]{64}\"", "\"hash\":\"\"");
        assertArrayEquals(canonical, run(unsigned.getBytes(StandardCharsets.UTF_8), "seal"));
        byte[] stale = new String(example, StandardCharsets.UTF_8)
                .replace("genesis:public-starter", "changed source").getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> run(stale, "canonicalize"));
    }

    @Test void rejectsMalformedUtf8OversizedInputAndIncompleteCommands() {
        assertThrows(IllegalArgumentException.class, () -> run(new byte[] {(byte) 0xc3, 0x28}, "canonicalize"));
        assertThrows(IllegalArgumentException.class, () -> run(new byte[DesignCodec.MAX_DOCUMENT_BYTES + 1], "seal"));
        assertThrows(IllegalArgumentException.class, () -> run(new byte[0], "verify"));
        assertThrows(IllegalArgumentException.class, () -> run(new byte[0], "verify", "1-1-1-1-1", "0".repeat(64)));
    }
}
