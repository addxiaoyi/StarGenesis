package dev.stargenesis.paper.design;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.SignedDesignCodec;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

final class DesignCommandFixtures {
    static final UUID OWNER = new UUID(0, 10101), OTHER = new UUID(0, 10102);
    static final String KEY = "publisher.command-test";

    static final class Sender {
        final List<String> messages = new ArrayList<>();
        boolean imports = true, publishers = true, blueprints = true, arenas = true, programs = true, failPermission, failSend;
        int sendCalls;
        UUID owner = OWNER;
        Runnable afterMessage = () -> { };
        final CommandSender console = proxy(CommandSender.class);
        final Player player = proxy(Player.class);

        private <T> T proxy(Class<T> type) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (object, method, args) -> {
                return switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "hasPermission" -> {
                        if (failPermission) throw new IllegalStateException("private permission service");
                        yield switch ((String) args[0]) {
                            case "stargenesis.import" -> imports;
                            case "stargenesis.publishers" -> publishers;
                            case "stargenesis.blueprint" -> blueprints;
                            case "stargenesis.arena" -> arenas;
                            case "stargenesis.program" -> programs;
                            default -> throw new AssertionError("Unexpected permission: " + args[0]);
                        };
                    }
                    case "sendMessage" -> {
                        sendCalls++;
                        if (failSend) throw new IllegalStateException("closed response buffer");
                        messages.add((String) args[0]); afterMessage.run(); yield null;
                    }
                    default -> throw new AssertionError("Unexpected sender operation: " + method.getName());
                };
            }));
        }
    }

    static KeyPair trusted(Path root, String keyId) throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.createDirectories(root.resolve("trusted-publishers"));
        Files.writeString(root.resolve("trusted-publishers").resolve(keyId + ".pub"), pem(keys));
        return keys;
    }

    static String pem(KeyPair keys) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }

    static PublisherKeyStore publishers(Path root, int count) throws Exception {
        KeyPair keys = trusted(root, "key-00");
        for (int i = 1; i < count; i++) Files.writeString(root.resolve("trusted-publishers").resolve(String.format("key-%02d.pub", i)), pem(keys));
        return new PublisherKeyStore(root.resolve("trusted-publishers"));
    }

    static SignedDesignPackageStore imports(Path root, int count) throws Exception {
        KeyPair keys = trusted(root, KEY);
        var store = new SignedDesignPackageStore(root);
        for (int i = 0; i < count; i++) {
            stage(root, keys, String.format("design-%02d", i), "command-test");
            store.install(OWNER, String.format("design-%02d", i));
        }
        return store;
    }

    static DesignDocument stage(Path root, KeyPair keys, String alias, String source) throws Exception {
        var document = new Blueprint(new DesignMetadata(new DesignId("player:" + alias), 1, "1.0.0", OWNER,
                source, List.of(), "", new DesignPermissions(false, false, Set.of())),
                List.of(new Blueprint.Component("core", "core", 0, 0, 0, 0)), List.of());
        return stageDocument(root, keys, alias, document);
    }

    static dev.stargenesis.design.ArenaRuleset stageArena(Path root, KeyPair keys, String alias) throws Exception {
        var metadata = new DesignMetadata(new DesignId("player:" + alias), 1, "1.0.0", OWNER,
                "signed-arena-test", List.of(), "", new DesignPermissions(false, false, Set.of()));
        return (dev.stargenesis.design.ArenaRuleset) stageDocument(root, keys, alias,
                new dev.stargenesis.design.ArenaRuleset(metadata, 24, 18, 900, 8));
    }

    static dev.stargenesis.design.Program stageProgram(Path root, KeyPair keys, String alias) throws Exception {
        var metadata = new DesignMetadata(new DesignId("player:" + alias), 1, "1.0.0", OWNER,
                "signed-program-test", List.of(), "", new DesignPermissions(false, false, Set.of()));
        return (dev.stargenesis.design.Program) stageDocument(root, keys, alias,
                new dev.stargenesis.design.Program(metadata, List.of(new dev.stargenesis.design.Program.Node("wait",
                        dev.stargenesis.design.Program.Operation.WAIT, dev.stargenesis.design.Program.ValueType.NONE,
                        dev.stargenesis.design.Program.ValueType.NONE, Map.of())), List.of(), 32));
    }

    static DesignDocument stageDocument(Path root, KeyPair keys, String alias, DesignDocument document) throws Exception {
        var designs = new DesignCodec();
        var sealed = designs.load(designs.seal(document));
        Files.createDirectories(root.resolve("design-inbox"));
        Files.writeString(root.resolve("design-inbox").resolve(alias + ".json"),
                new SignedDesignCodec(designs).sign(sealed, KEY, keys.getPrivate()));
        return sealed;
    }

    static class TrustAccess implements PublisherTrustController.Access {
        final PublisherKeyStore real;
        int lists, adds, revokes, migrations;
        Runnable afterRead = () -> { };
        IOException failure;
        TrustAccess(PublisherKeyStore real) { this.real = real; }
        public List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException {
            lists++;
            if (failure != null) throw failure;
            var result = real.listEntries(); afterRead.run(); return result;
        }
        public PublisherKeyStore.PublisherEntry addFromInbox(String key, String alias) throws IOException {
            adds++; if (failure != null) throw failure; return real.addFromInbox(key, alias);
        }
        public PublisherKeyStore.PublisherEntry revoke(String key, String reason) throws IOException {
            revokes++; if (failure != null) throw failure; return real.revoke(key, reason);
        }
        public PublisherKeyStore.HistoryCapacity migrateLegacyHistory() throws IOException {
            migrations++; if (failure != null) throw failure; return real.migrateLegacyHistory();
        }
        int calls() { return lists + adds + revokes + migrations; }
    }

    static class ImportAccess implements DesignImportController.Access {
        final SignedDesignPackageStore real;
        int lists, loads, installs;
        Runnable afterRead = () -> { };
        IOException failure;
        ImportAccess(SignedDesignPackageStore real) { this.real = real; }
        public List<SignedDesignPackageStore.Imported> list(UUID owner) throws IOException {
            lists++; if (failure != null) throw failure;
            var result = real.list(owner); afterRead.run(); return result;
        }
        public DesignDocument load(UUID owner, DesignId id) throws IOException {
            loads++; if (failure != null) throw failure;
            var result = real.load(owner, id); afterRead.run(); return result;
        }
        public SignedDesignPackageStore.Imported install(UUID owner, String alias) throws IOException {
            installs++; if (failure != null) throw failure; return real.install(owner, alias);
        }
        int calls() { return lists + loads + installs; }
    }

    static void safeLines(List<String> messages) {
        assertFalse(messages.isEmpty());
        for (String line : messages) {
            assertTrue(line.codePointCount(0, line.length()) <= 512, line);
            assertFalse(line.codePoints().anyMatch(point -> Character.isISOControl(point)
                    || Character.getType(point) == Character.FORMAT || Character.getType(point) == Character.LINE_SEPARATOR
                    || Character.getType(point) == Character.PARAGRAPH_SEPARATOR || point == '§'), line);
        }
    }

    static Map<String, String> savedData(Path root) throws Exception {
        var result = new TreeMap<String, String>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".json") || name.endsWith(".pub"))
                    result.put(root.relativize(file).toString(), java.util.HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }
}
