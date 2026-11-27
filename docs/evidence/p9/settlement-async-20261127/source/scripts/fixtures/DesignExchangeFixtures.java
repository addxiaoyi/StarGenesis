import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/** Generate public verification vectors with the production Java signer; no private key is exported. */
public final class DesignExchangeFixtures {
    public static void main(String[] args) throws Exception {
        DesignCodec codec = new DesignCodec();
        DesignExchange exchange = new DesignExchange(codec);
        var key = DesignExchange.newSigningKey();
        String[] examples = {"blueprint", "program", "protocol", "contract", "arena_ruleset", "arena_ruleset-v2"};
        StringBuilder json = new StringBuilder("[\n");
        for (int i = 0; i < examples.length; i++) {
            String document;
            try (var input = DesignExchangeFixtures.class.getResourceAsStream("/examples/" + examples[i] + ".json")) {
                document = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (i == 0) {
                document = document.replace("genesis:public-starter", "互操作 / café / 🌌")
                        .replaceFirst("\"hash\":\\s*\"[0-9a-f]{64}\"", "\"hash\":\"\"");
                document = codec.seal(document);
            }
            var artifact = exchange.sign(document, key);
            if (i > 0) json.append(",\n");
            json.append("  {\"example\":\"").append(examples[i]).append("\",\"author\":\"")
                    .append(artifact.author()).append("\",\"keyFingerprint\":\"")
                    .append(artifact.keyFingerprint()).append("\",\"artifactBase64\":\"")
                    .append(Base64.getEncoder().encodeToString(artifact.encode())).append("\"}");
        }
        Files.writeString(Path.of(args[0]), json.append("\n]\n"), StandardCharsets.UTF_8);
    }
}
