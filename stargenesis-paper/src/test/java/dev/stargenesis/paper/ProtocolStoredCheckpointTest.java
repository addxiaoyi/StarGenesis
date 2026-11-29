package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolMessage;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolStoredCheckpointTest {
    @TempDir Path directory;
    private final UUID owner = new UUID(0, 1);
    private final NamespacedKey inbox = new NamespacedKey("stargenesis", "protocol-inbox-v1");
    private final NamespacedKey chips = new NamespacedKey("stargenesis", "protocol-chips-v1");

    @Test void malformedInboxIsUnavailableWithoutDiscardingItsReceiptOrFallingBackToLegacy() throws IOException {
        var original = new ProtocolInboxCheckpoint(owner, List.of(), Map.of(new UUID(0, 2), ProtocolRelayReceipt.legacy(200L)));
        byte[] encoded = ProtocolInboxCheckpointCodec.encode(original);
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "protocol-inbox", inbox);
        var player = player(Map.of(inbox, ProtocolInboxCheckpointCodec.encode(ProtocolInboxCheckpoint.empty(owner))));
        for (byte[] invalid : invalidVariants(encoded)) {
            files.save(owner, "protocol-inbox", Map.of(inbox.getKey(), invalid));
            byte[] stored = Files.readAllBytes(files.path(owner, "protocol-inbox"));
            var failure = assertThrows(PlayerStateStore.UnavailableException.class,
                    () -> store.get(player, inbox, ProtocolInboxCheckpointCodec::decode));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause().getCause());
            assertTrue(failure.getMessage().contains(failure.getCause().getCause().getMessage()));
            assertArrayEquals(stored, Files.readAllBytes(files.path(owner, "protocol-inbox")));
            files.save(owner, "protocol-inbox", Map.of(inbox.getKey(), encoded));
            assertEquals(original, store.get(player, inbox, ProtocolInboxCheckpointCodec::decode));
        }
    }

    @Test void malformedChipIsUnavailableInsteadOfReportingAnUnequippedRecipient() throws IOException {
        var original = ProtocolChipState.empty(owner).unlock(ProtocolChipState.STARTER_PROTOCOL_ID)
                .equip(ProtocolChipState.STARTER_PROTOCOL_ID);
        byte[] encoded = ProtocolChipStateCodec.encode(original);
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "protocol-chips", chips);
        var player = player(Map.of(chips, ProtocolChipStateCodec.encode(ProtocolChipState.empty(owner))));
        for (byte[] invalid : invalidVariants(encoded)) {
            files.save(owner, "protocol-chips", Map.of(chips.getKey(), invalid));
            byte[] stored = Files.readAllBytes(files.path(owner, "protocol-chips"));
            assertThrows(PlayerStateStore.UnavailableException.class,
                    () -> store.get(player, chips, ProtocolChipStateCodec::decode));
            assertArrayEquals(stored, Files.readAllBytes(files.path(owner, "protocol-chips")));
            files.save(owner, "protocol-chips", Map.of(chips.getKey(), encoded));
            assertEquals(original, store.get(player, chips, ProtocolChipStateCodec::decode));
        }
    }

    @Test void emptyAuthoritativeRecordDoesNotDecodeOrResurrectLegacyContent() {
        var legacy = new HashMap<NamespacedKey, byte[]>();
        var player = player(legacy);
        var store = new PlayerStateStore(new PlayerStateFileStore(directory), "protocol-inbox", inbox);
        var decoded = new AtomicBoolean();
        assertNull(store.get(player, inbox, (bytes, id) -> { decoded.set(true); return new Object(); }));
        legacy.put(inbox, ProtocolInboxCheckpointCodec.encode(ProtocolInboxCheckpoint.empty(owner)));
        assertNull(store.get(player, inbox, (bytes, id) -> { decoded.set(true); return new Object(); }));
        assertFalse(decoded.get());
    }

    @Test void invalidLegacyCheckpointStaysAuthoritativeAfterMigrationUntilExplicitRepair() throws IOException {
        var legacy = new HashMap<NamespacedKey, byte[]>();
        legacy.put(inbox, new byte[] {1, 2, 3});
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "protocol-inbox", inbox);
        var player = player(legacy);
        assertThrows(PlayerStateStore.UnavailableException.class,
                () -> store.get(player, inbox, ProtocolInboxCheckpointCodec::decode));
        byte[] stored = Files.readAllBytes(files.path(owner, "protocol-inbox"));
        legacy.put(inbox, ProtocolInboxCheckpointCodec.encode(ProtocolInboxCheckpoint.empty(owner)));
        assertThrows(PlayerStateStore.UnavailableException.class,
                () -> store.get(player, inbox, ProtocolInboxCheckpointCodec::decode));
        assertArrayEquals(stored, Files.readAllBytes(files.path(owner, "protocol-inbox")));
    }

    @Test void fullValidInboxRemainsAnOrdinaryCapacityRejectionAndKeepsReceipts() throws IOException {
        List<ProtocolInboxEntry> entries = new ArrayList<>();
        for (int index = 0; index < ProtocolInboxCheckpoint.MAX_MESSAGES; index++) entries.add(entry(index));
        var packet = new ProtocolRelayPacket("source", "target", new UUID(0, 9), new UUID(0, 2), "Sender", owner,
                "genesis:protocol", "8:sequence=1:1", 1, 200);
        var full = new ProtocolInboxCheckpoint(owner, entries, Map.of(packet.messageId(),
                new ProtocolRelayReceipt(200, ProtocolRelayPacketCodec.requestDigest(packet))));
        var files = new PlayerStateFileStore(directory);
        files.save(owner, "protocol-inbox", Map.of(inbox.getKey(), ProtocolInboxCheckpointCodec.encode(full)));
        var store = new PlayerStateStore(files, "protocol-inbox", inbox);
        var player = player(Map.of());
        byte[] stored = Files.readAllBytes(files.path(owner, "protocol-inbox"));
        var loaded = store.get(player, inbox, ProtocolInboxCheckpointCodec::decode);
        assertEquals(full, loaded);
        assertThrows(IllegalArgumentException.class,
                () -> loaded.appendRelay(new ProtocolRelayPacket("source", "target", new UUID(0, 10), new UUID(0, 2), "Sender", owner,
                        "genesis:protocol", "8:sequence=1:1", 1, 200), 10));
        assertSame(loaded, loaded.appendRelay(packet, 10));
        assertArrayEquals(stored, Files.readAllBytes(files.path(owner, "protocol-inbox")));
    }

    @Test void uncertainOuterCommitRetainsItsRestartDiagnosticAndNeverCallsTheDecoder() {
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            throw new IOException("lost commit result");
        });
        var store = new PlayerStateStore(files, "protocol-inbox", inbox);
        var player = player(Map.of(inbox, ProtocolInboxCheckpointCodec.encode(ProtocolInboxCheckpoint.empty(owner))));
        var decoded = new AtomicBoolean();
        var failure = assertThrows(PlayerStateStore.UnavailableException.class,
                () -> store.get(player, inbox, (bytes, id) -> { decoded.set(true); return new Object(); }));
        assertInstanceOf(PlayerStateFileStore.CommitUncertainException.class, failure.getCause());
        assertTrue(failure.getMessage().contains("重启服务器"));
        assertEquals(failure.getMessage(), PlayerStateStore.failureMessage("消息未保存：", failure));
        assertFalse(decoded.get());
    }

    private List<byte[]> invalidVariants(byte[] valid) {
        byte[] version = valid.clone(); ByteBuffer.wrap(version).putInt(4, 999);
        byte[] foreignOwner = valid.clone(); foreignOwner[8] ^= (byte) 0xff;
        return List.of(version, foreignOwner, Arrays.copyOf(valid, 8), Arrays.copyOf(valid, valid.length + 1));
    }

    private ProtocolInboxEntry entry(int sequence) {
        return new ProtocolInboxEntry(new ProtocolMessage(sequence, 1, 200,
                new AgentId(new UUID(0, 2)), new AgentId(owner), "genesis:protocol", "8:sequence=1:1"),
                "Sender", new UUID(0, 3));
    }

    private Player player(Map<NamespacedKey, byte[]> legacy) {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PersistentDataContainer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        byte[] bytes = legacy.get(args[0]); return bytes == null ? null : bytes.clone();
                    }
                    throw new AssertionError("Unexpected PDC access: " + method.getName());
                });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "getPersistentDataContainer" -> pdc;
                    default -> throw new AssertionError("Unexpected player access: " + method.getName());
                });
    }
}
