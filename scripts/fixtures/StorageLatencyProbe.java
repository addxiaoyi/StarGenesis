package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;
import dev.stargenesis.integrations.SettlementPlan;
import dev.stargenesis.integrations.SettlementTransfer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.stargenesis.integrations.SettlementCheckpoint.State.*;

/** Local storage latency diagnostic; all warmup and measured samples are retained, no acceptance gate. */
public final class StorageLatencyProbe {
    private static final UUID ACTOR = new UUID(0, 201), SAGA = new UUID(0, 202);
    private static final SettlementPlan PLAN = new SettlementPlan(SAGA, ACTOR, "latency-fixture",
            List.of(new SettlementTransfer("buyer", "seller", "ore", 12)));
    private static final ExtensionGrant GRANT = new ExtensionGrant("extension.latency", "Latency", "1.0.0",
            "a".repeat(64), Set.of("settlement.observe"));
    private static final SettlementCheckpoint BEFORE = new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, 2, "");
    private static final SettlementCheckpoint AFTER = new SettlementCheckpoint(PLAN, APPLYING, 1, 3, "");

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || args.length == 2 && !args[1].equals("maximum-audit"))
            throw new IllegalArgumentException("EMPTY_DATA_DIRECTORY [maximum-audit]");
        Path root = Path.of(args[0]); Files.createDirectory(root);
        if (args.length == 2) { maximumAudit(root); return; }
        var player = new PlayerStateFileStore(root.resolve("player"));
        byte[] field = new byte[16 * 1024]; Arrays.fill(field, (byte) 42);
        player.save(ACTOR, "lab", Map.of("checkpoint", field));
        measure("player-16k-save", 20, 200, () -> player.save(ACTOR, "lab", Map.of("checkpoint", field)));
        measure("player-16k-load", 20, 200, () -> check(Arrays.equals(field, player.load(ACTOR, "lab").orElseThrow().get("checkpoint"))));
        var factory = new FactoryCheckpointStore(root.resolve("factory"));
        var checkpoint = FactorySession.start(List.of(new UUID(0, 1), new UUID(0, 2), new UUID(0, 3), new UUID(0, 4))).checkpoint();
        factory.save(checkpoint);
        measure("factory-idle-save", 20, 200, () -> factory.save(checkpoint));
        measure("factory-idle-load", 20, 200, () -> check(factory.load().orElseThrow().equals(checkpoint)));
        var trust = new DesignSigningTrustFileStore(root.resolve("trust"));
        byte[] key = HexFormat.of().parseHex("302a300506032b6570032100d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        trust.trust(ACTOR, key);
        measure("trust-replace", 20, 200, () -> trust.trust(ACTOR, key));
        measure("trust-lookup", 20, 200, () -> check(Arrays.equals(key, trust.publicKey(ACTOR).orElseThrow())));
        var codec = new DesignCodec();
        ArenaRuleset arena;
        try (var input = StorageLatencyProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            if (input == null) throw new IllegalStateException("Missing bundled fixture");
            arena = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var published = new PublishedDesignStore(root.resolve("design/published-designs"), codec);
        published.seedBundled(arena);
        measure("published-one-list", 20, 200, () -> check(published.list(DesignKind.ARENA_RULESET).equals(List.of(arena))));
        var sagas = new SettlementSagaFileStore(root.resolve("sagas"));
        sagas.save(new SettlementCheckpoint(PLAN, PREPARED, 0, 0, ""));
        sagas.save(new SettlementCheckpoint(PLAN, APPLYING, 0, 1, ""));
        sagas.save(BEFORE);
        long[] revision = {2};
        measure("saga-save-review", 20, 200, () -> sagas.save(new SettlementCheckpoint(PLAN, APPLY_REVIEW, 0, ++revision[0], "")));
        measure("saga-find", 20, 200, () -> check(sagas.find(SAGA).orElseThrow().revision() == revision[0]));
        var audit = new SettlementRecoveryAuditStore(root.resolve("audit-write"));
        measure("audit-record-growing-1-to-220", 20, 200, () -> audit.record("CONSOLE", GRANT, BEFORE, AFTER));
        check(audit.readPage(SAGA, 1).total() == 220);
        for (int count : List.of(1, 256, 4096)) {
            Path data = root.resolve("audit-read-" + count), directory = data.resolve("settlement-recovery");
            Files.createDirectories(directory);
            for (int index = 0; index < count; index++) {
                UUID id = new UUID(0, index + 1);
                Files.write(directory.resolve(id + ".review"), decision(id, BEFORE, AFTER));
            }
            var reader = new SettlementRecoveryAuditStore(data);
            measure("audit-page-of-" + count, 5, count == 4096 ? 30 : 100,
                    () -> check(reader.readPage(SAGA, 1).total() == count));
        }
        System.out.println("{\"complete\":true,\"operations\":13,\"saga_revision\":" + revision[0] + ",\"audit_records\":220}");
    }

    private static void measure(String name, int warmup, int samples, Action action) throws Exception {
        long[] elapsed = new long[warmup + samples];
        for (int index = 0; index < elapsed.length; index++) {
            long start = System.nanoTime(); action.run(); elapsed[index] = System.nanoTime() - start;
        }
        System.out.println("{\"operation\":\"" + name + "\",\"warmup\":" + warmup + ",\"nanoseconds\":" + Arrays.toString(elapsed) + "}");
    }

    /** Fixed fixture layout, installed before measurement; reads still use the production validator. */
    private static byte[] decision(UUID id, SettlementCheckpoint before, SettlementCheckpoint after) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(body)) {
            out.writeInt(0x53475231); out.writeUTF(id.toString()); out.writeUTF("CONSOLE");
            out.writeUTF(GRANT.id()); out.writeUTF(GRANT.providerVersion()); out.writeUTF(GRANT.artifactSha256());
            for (var checkpoint : List.of(before, after)) {
                byte[] encoded = SettlementSagaFileStore.encode(checkpoint); out.writeInt(encoded.length); out.write(encoded);
            }
        }
        byte[] encoded = body.toByteArray(); body.write(MessageDigest.getInstance("SHA-256").digest(encoded));
        return body.toByteArray();
    }

    private static void maximumAudit(Path root) throws Exception {
        var plan = new SettlementPlan(SAGA, ACTOR, "p".repeat(64), java.util.Collections.nCopies(16,
                new SettlementTransfer("一".repeat(128), "丁".repeat(128), "丂".repeat(128), 1_000_000_000_000L)));
        var before = new SettlementCheckpoint(plan, APPLY_REVIEW, 15, 90, "七".repeat(240));
        var after = new SettlementCheckpoint(plan, APPLYING, 16, 91, "");
        int bytes = decision(new UUID(0, 1), before, after).length;
        for (int count : List.of(256, 4096)) {
            Path data = root.resolve("audit-read-" + count), directory = data.resolve("settlement-recovery");
            Files.createDirectories(directory);
            for (int index = 0; index < count; index++) {
                UUID id = new UUID(0, index + 1);
                Files.write(directory.resolve(id + ".review"), decision(id, before, after));
            }
            var reader = new SettlementRecoveryAuditStore(data);
            measure("audit-maximum-plan-page-of-" + count, 3, 12,
                    () -> check(reader.readPage(SAGA, 1).total() == count));
        }
        System.out.println("{\"complete\":true,\"operations\":2,\"record_bytes\":" + bytes + "}");
    }
    private static void check(boolean condition) { if (!condition) throw new AssertionError("State validation failed"); }
    @FunctionalInterface private interface Action { void run() throws Exception; }
}
