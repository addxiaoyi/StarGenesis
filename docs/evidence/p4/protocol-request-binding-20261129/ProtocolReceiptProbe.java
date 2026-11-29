package dev.stargenesis.paper;

import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Protocol;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Runs packaged storage transactions, records actual recovery barriers and asserts no worker Bukkit access. */
public final class ProtocolReceiptProbe {
    private static final UUID OWNER = new UUID(0, 1), SENDER = new UUID(0, 2), ID = new UUID(0, 3);
    private static final NamespacedKey CHIP = new NamespacedKey("stargenesis", "protocol-chips-v1");
    private static final NamespacedKey INBOX = new NamespacedKey("stargenesis", "protocol-inbox-v1");
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]); Files.createDirectory(root);
        Protocol protocol;
        try (var input = ProtocolReceiptProbe.class.getResourceAsStream("/examples/protocol.json")) {
            protocol = (Protocol) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        Thread playerThread = Thread.currentThread();
        for (String scenario : List.of("first", "equipped-replay", "reset-replay", "denied-replay", "damaged-chip-replay",
                "damaged-inbox-denied", "denied-new", "expired-replay", "expired-admission", "changed-payload", "changed-source", "changed-expiry", "legacy-replay")) {
            Path directory = Files.createDirectory(root.resolve(scenario));
            var ordinary = new PlayerStateFileStore(directory);
            var packet = new ProtocolRelayPacket("source", "target", ID, SENDER, "Sender", OWNER,
                    "genesis:protocol", "8:sequence=1:7", 1_000, 121_000);
            var chip = ProtocolChipState.empty(OWNER).unlock("genesis:protocol").equip("genesis:protocol");
            if (scenario.equals("reset-replay")) chip = ProtocolChipState.empty(OWNER);
            ordinary.save(OWNER, "protocol-chips", Map.of(CHIP.getKey(), ProtocolChipStateCodec.encode(chip)));
            var checkpoint = ProtocolInboxCheckpoint.empty(OWNER);
            if (!scenario.equals("first") && !scenario.equals("denied-new")) {
                try {
                    var method = ProtocolInboxCheckpoint.class.getDeclaredMethod("appendRelay", ProtocolRelayPacket.class, long.class);
                    method.setAccessible(true); checkpoint = (ProtocolInboxCheckpoint) method.invoke(checkpoint, packet, 1_000L);
                } catch (NoSuchMethodException baseline) {
                    var entry = new ProtocolInboxEntry(new dev.stargenesis.sim.ProtocolMessage(3, 1_000, 121_000,
                            new dev.stargenesis.api.sim.AgentId(SENDER), new dev.stargenesis.api.sim.AgentId(OWNER),
                            "genesis:protocol", "8:sequence=1:7"), "Sender", ID);
                    var method = ProtocolInboxCheckpoint.class.getDeclaredMethod("appendRelay", ProtocolInboxEntry.class, UUID.class, long.class, long.class);
                    method.setAccessible(true); checkpoint = (ProtocolInboxCheckpoint) method.invoke(checkpoint, entry, ID, 121_000L, 1_000L);
                }
                checkpoint = checkpoint.clearMessages();
            }
            byte[] encoded = ProtocolInboxCheckpointCodec.encode(checkpoint);
            if (scenario.equals("legacy-replay")) {
                var legacy = new java.io.ByteArrayOutputStream();
                var output = new java.io.DataOutputStream(legacy);
                output.writeInt(0x53475049); output.writeInt(2); output.writeLong(0); output.writeLong(1);
                output.writeInt(0); output.writeInt(1); output.writeLong(0); output.writeLong(3); output.writeLong(121_000);
                output.close(); encoded = legacy.toByteArray();
            }
            ordinary.save(OWNER, "protocol-inbox", Map.of(INBOX.getKey(), encoded));
            var originalPacket = ProtocolRelayPacketCodec.encode(packet, new byte[32]);
            packet = new ProtocolRelayPacket(scenario.equals("changed-source") ? "other" : "source", "target", ID, SENDER,
                    "Sender", OWNER, "genesis:protocol", scenario.equals("changed-payload") ? "8:sequence=1:8" : "8:sequence=1:7",
                    1_000, scenario.equals("changed-expiry") ? 120_999 : 121_000);
            Files.write(directory.resolve("original.packet"), originalPacket);
            Files.write(directory.resolve("attempted.packet"), ProtocolRelayPacketCodec.encode(packet, new byte[32]));
            if (scenario.equals("damaged-chip-replay")) Files.write(ordinary.path(OWNER, "protocol-chips"), new byte[] {1});
            if (scenario.equals("damaged-inbox-denied")) Files.write(ordinary.path(OWNER, "protocol-inbox"), new byte[] {1});
            boolean permission = !scenario.equals("denied-replay") && !scenario.equals("denied-new") && !scenario.equals("damaged-inbox-denied");
            var pdc = (PersistentDataContainer) Proxy.newProxyInstance(ProtocolReceiptProbe.class.getClassLoader(),
                    new Class<?>[] {PersistentDataContainer.class}, (object, method, values) -> {
                        if (Thread.currentThread() != playerThread) throw new AssertionError("PDC on worker");
                        return null;
                    });
            Player player = (Player) Proxy.newProxyInstance(ProtocolReceiptProbe.class.getClassLoader(), new Class<?>[] {Player.class},
                    (object, method, values) -> {
                        if (Thread.currentThread() != playerThread) throw new AssertionError("Player on worker");
                        return switch (method.getName()) {
                            case "getUniqueId" -> OWNER;
                            case "getPersistentDataContainer" -> pdc;
                            case "hasPermission" -> permission;
                            default -> throw new AssertionError(method.getName());
                        };
                    });
            AtomicInteger barriers = new AtomicInteger(), writes = new AtomicInteger();
            var files = new PlayerStateFileStore(directory, (temporary, target) -> {
                writes.incrementAndGet(); Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }, path -> {
                PlayerStateFileStore.forceDirectory(path);
                if (path.getFileName().toString().equals(OWNER.toString())) barriers.incrementAndGet();
            });
            var callbacks = new LinkedBlockingQueue<Runnable>();
            var store = new ProtocolPlayerStore(CHIP, INBOX, files, (who, work, retired) -> { callbacks.add(work); return true; },
                    (message, failure) -> { throw new AssertionError(message, failure); }, () -> 0,
                    () -> scenario.equals("expired-replay") ? 121_000L : 1_000L);
            byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
            byte[] chipBefore = Files.readAllBytes(ordinary.path(OWNER, "protocol-chips"));
            AtomicBoolean answered = new AtomicBoolean(); var answer = new AtomicReference<Boolean>();
            try {
                store.connected(player);
                store.receiveRelay(player, packet, protocol, () -> !scenario.equals("expired-admission"), value -> {
                    if (!answered.compareAndSet(false, true)) throw new AssertionError("Repeated answer"); answer.set(value);
                });
                if (!answered.get()) {
                    Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
                    if (callback == null) throw new AssertionError("Missing callback"); callback.run();
                }
                byte[] after = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
                boolean chipUnchanged = Arrays.equals(chipBefore, Files.readAllBytes(ordinary.path(OWNER, "protocol-chips")));
                System.out.printf(Locale.ROOT,
                    "{\"case\":\"%s\",\"ack\":%s,\"barriers\":%d,\"writes\":%d,\"inbox_unchanged\":%s,\"chip_unchanged\":%s,\"inbox_sha256\":\"%s\"}%n",
                    scenario, answer.get(), barriers.get(), writes.get(), Arrays.equals(before, after), chipUnchanged,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(after)));
            } finally { if (!store.close()) throw new AssertionError("Worker did not close"); }
        }
    }
}
