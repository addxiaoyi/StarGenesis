package dev.stargenesis.design;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Offline schema/canonicalization boundary for external signing tools. Never accepts private keys. */
public final class DesignExchangeCli {
    private DesignExchangeCli() { }

    public static void main(String[] args) {
        try {
            run(args, System.in, System.out);
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            System.err.println("Design validation failed: " + failure.getMessage());
            System.exit(1);
        }
    }

    static void run(String[] args, InputStream input, OutputStream output) throws IOException {
        if (args.length == 1 && (args[0].equals("canonicalize") || args[0].equals("seal"))) {
            byte[] bytes = bounded(input, DesignCodec.MAX_DOCUMENT_BYTES);
            String json = new String(bytes, StandardCharsets.UTF_8);
            if (!Arrays.equals(bytes, json.getBytes(StandardCharsets.UTF_8)))
                throw new IllegalArgumentException("Design JSON contains invalid UTF-8");
            DesignCodec codec = new DesignCodec();
            String canonical = args[0].equals("seal") ? codec.seal(json) : codec.write(codec.load(json));
            output.write(canonical.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (args.length == 3 && args[0].equals("verify")) {
            UUID author = UUID.fromString(args[1]);
            if (!author.toString().equals(args[1].toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Expected author must be a canonical UUID");
            String fingerprint = args[2];
            if (!fingerprint.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Expected key fingerprint must be a lowercase SHA-256 hash");
            byte[] encoded = bounded(input, SignedDesignArtifact.MAX_ARTIFACT_BYTES);
            SignedDesignArtifact artifact = SignedDesignArtifact.decode(encoded);
            DesignExchange.VerifiedDesign verified = new DesignExchange(new DesignCodec()).verify(encoded, id ->
                    id.equals(author) && DesignExchange.fingerprint(artifact.publicKey()).equals(fingerprint)
                            ? Optional.of(artifact.publicKey()) : Optional.empty());
            var metadata = verified.document().metadata();
            new ObjectMapper().writeValue(output, Map.of(
                    "valid", true, "author", metadata.author().toString(),
                    "keyFingerprint", verified.keyFingerprint(), "kind", verified.document().kind().name(),
                    "id", metadata.id().value(), "version", metadata.version(),
                    "designHash", metadata.hash(), "artifactSha256", DesignExchange.fingerprint(encoded)));
            return;
        }
        throw new IllegalArgumentException("Usage: canonicalize | seal | verify <expected-author-uuid> <expected-key-fingerprint>; input is stdin");
    }

    private static byte[] bounded(InputStream input, int limit) throws IOException {
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) throw new IllegalArgumentException("Input exceeds its byte budget");
        return bytes;
    }
}
