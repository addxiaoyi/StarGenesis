import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Generates signed archive inputs offline; every runtime import goes through the production console command. */
public final class DesignLibraryFixtures {
    private static final DesignCodec CODEC = new DesignCodec();
    private static final DesignExchange EXCHANGE = new DesignExchange(CODEC);
    private static final java.security.KeyPair KEY = DesignExchange.newSigningKey();
    private static Path output;

    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]); Files.createDirectories(output);
        UUID owner = UUID.fromString(args[1]), editor = UUID.fromString(args[2]);
        UUID revoked = new UUID(0, 701), rotated = new UUID(0, 702);
        var publicAcl = new DesignPermissions(true, true, Set.of());
        for (DesignKind kind : List.of(DesignKind.BLUEPRINT, DesignKind.PROGRAM)) {
            String prefix = kind.name().toLowerCase(java.util.Locale.ROOT);
            for (int index = 0; index < 43; index++) write(prefix + "-" + String.format("%03d", index), kind,
                    "library:" + prefix + "/" + String.format("%03d", index), "1.0.0", owner, publicAcl, "public");
            write(prefix + "-readonly", kind, "library:" + prefix + "/readonly", "1.0.0", owner,
                    new DesignPermissions(true, false, Set.of()), "read-only");
            write(prefix + "-editor", kind, "library:" + prefix + "/editor", "1.0.0", owner,
                    new DesignPermissions(false, true, Set.of(editor)), "private editor");
            write(prefix + "-author", kind, "library:" + prefix + "/author", "1.0.0", owner,
                    new DesignPermissions(false, true, Set.of()), "private author");
            write(prefix + "-revoked", kind, "library:" + prefix + "/revoked", "1.0.0", revoked, publicAcl, "revoked");
            write(prefix + "-rotated", kind, "library:" + prefix + "/rotated", "1.0.0", rotated, publicAcl, "rotated");
            write(prefix + "-version2", kind, "library:" + prefix + "/versions", "2.0.0", owner, publicAcl, "version2");
            write(prefix + "-version10", kind, "library:" + prefix + "/versions", "10.0.0", owner, publicAcl, "version10");
            write(prefix + "-duplicate-author", kind, "library:" + prefix + "/versions", "10.0.0", editor, publicAcl, "distinct author");
        }
        for (String kind : List.of("protocol", "contract")) {
            try (var in = DesignLibraryFixtures.class.getResourceAsStream("/examples/" + kind + ".json")) {
                String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                Files.writeString(output.resolve(kind + ".json"), json);
                Files.write(output.resolve(kind + ".sgdesign"), EXCHANGE.sign(json, KEY).encode());
            }
        }
        var replacement = DesignExchange.newSigningKey();
        Files.writeString(output.resolve("publishers.json"), "{\"publicKeyBase64\":\""
                + Base64.getEncoder().encodeToString(KEY.getPublic().getEncoded()) + "\",\"rotatedKeyBase64\":\""
                + Base64.getEncoder().encodeToString(replacement.getPublic().getEncoded()) + "\",\"revoked\":\""
                + revoked + "\",\"rotated\":\"" + rotated + "\"}\n");
    }

    private static void write(String name, DesignKind kind, String id, String version, UUID author,
                              DesignPermissions acl, String source) throws Exception {
        DesignDocument base;
        try (var in = DesignLibraryFixtures.class.getResourceAsStream("/examples/" + kind.name().toLowerCase(java.util.Locale.ROOT) + ".json")) {
            base = CODEC.load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        var metadata = new DesignMetadata(new DesignId(id), 1, version, author, source, List.of(), "", acl);
        DesignDocument document = base instanceof Blueprint b ? new Blueprint(metadata, b.components(), b.connections())
                : new Program(metadata, ((Program) base).nodes(), ((Program) base).edges(), ((Program) base).maxInstructionsPerStep());
        String json = CODEC.writeEdited(document, author);
        Files.writeString(output.resolve(name + ".json"), json);
        Files.write(output.resolve(name + ".sgdesign"), EXCHANGE.sign(json, KEY).encode());
    }
}
