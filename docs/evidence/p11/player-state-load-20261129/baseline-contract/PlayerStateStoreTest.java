package dev.stargenesis.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class PlayerStateStoreTest {
    @TempDir Path directory;
    private final UUID owner = new UUID(0, 1);
    private final NamespacedKey draft = new NamespacedKey("stargenesis", "draft");
    private final NamespacedKey saved = new NamespacedKey("stargenesis", "saved");

    @Test void importsOnceThenKeepsCommittedFileAuthoritativeOverStalePdc() {
        Map<NamespacedKey, byte[]> pdc = new HashMap<>();
        pdc.put(draft, new byte[] {1});
        var player = player(pdc);
        var store = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertArrayEquals(new byte[] {1}, store.get(player, draft));
        store.set(player, Map.of(draft, new byte[] {2}, saved, new byte[] {3}));
        pdc.put(draft, new byte[] {90});
        pdc.put(saved, new byte[] {91});
        var restarted = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertArrayEquals(new byte[] {2}, restarted.get(player, draft));
        assertArrayEquals(new byte[] {3}, restarted.get(player, saved));
        assertArrayEquals(new byte[] {90}, pdc.get(draft));
    }

    @Test void emptyMigrationDoesNotLaterResurrectLegacySavedDesigns() {
        Map<NamespacedKey, byte[]> pdc = new HashMap<>();
        var player = player(pdc);
        var store = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertNull(store.get(player, saved));
        pdc.put(saved, new byte[] {1});
        assertNull(store.get(player, saved));
    }

    @Test void failedImportLeavesPdcIntactAndCanBeRetried() {
        Map<NamespacedKey, byte[]> pdc = Map.of(draft, new byte[] {1});
        var player = player(pdc);
        var failing = new PlayerStateFileStore(directory, (temporary, target) -> { throw new IOException("disk failure"); });
        var store = new PlayerStateStore(failing, "program", draft, saved);
        assertThrows(IllegalStateException.class, () -> store.get(player, draft));
        assertArrayEquals(new byte[] {1}, pdc.get(draft));
        assertFalse(Files.exists(failing.path(owner, "program")));
        var retried = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertArrayEquals(new byte[] {1}, retried.get(player, draft));
    }

    @Test void corruptedFileNeverFallsBackToLegacyPdc() throws IOException {
        Map<NamespacedKey, byte[]> pdc = Map.of(draft, new byte[] {1});
        var player = player(pdc);
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "program", draft, saved);
        store.set(player, draft, new byte[] {2});
        Files.write(files.path(owner, "program"), new byte[] {0});
        assertThrows(IllegalStateException.class, () -> store.get(player, draft));
        assertThrows(IllegalStateException.class, () -> store.set(player, draft, new byte[] {3}));
        assertArrayEquals(new byte[] {0}, Files.readAllBytes(files.path(owner, "program")));
    }

    @Test void uncertainSaveCannotOverwriteVisibleCommitOrReimportStalePdc() throws IOException {
        var player = player(Map.of(draft, new byte[] {90}, saved, new byte[] {91}));
        new PlayerStateFileStore(directory).save(owner, "program", Map.of("draft", new byte[] {1}));
        var moved = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved.set(true);
        }, path -> {
            if (moved.get()) throw new IOException("directory barrier failed");
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = new PlayerStateStore(files, "program", draft, saved);
        var failure = assertThrows(PlayerStateStore.UnavailableException.class,
                () -> store.set(player, Map.of(draft, new byte[] {2}, saved, new byte[] {3})));
        assertTrue(failure.getMessage().contains("个人状态读写已暂停"));
        assertTrue(failure.getMessage().contains("重启服务器"));
        assertEquals(failure.getMessage(), PlayerStateStore.failureMessage("操作未保存：", failure));
        assertEquals("操作未保存：invalid", PlayerStateStore.failureMessage("操作未保存：",
                new IllegalArgumentException("invalid")));
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.set(player, draft, new byte[] {1}));
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(player, saved));
        var restarted = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertArrayEquals(new byte[] {2}, restarted.get(player, draft));
        assertArrayEquals(new byte[] {3}, restarted.get(player, saved));
    }

    @Test void uncertainFirstImportDoesNotReadPdcAgainBeforeOrAfterRestart() {
        Map<NamespacedKey, byte[]> pdc = new HashMap<>();
        pdc.put(draft, new byte[] {1});
        var player = player(pdc);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            throw new IOException("lost first-import commit result");
        });
        var store = new PlayerStateStore(files, "program", draft, saved);
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(player, draft));
        pdc.put(draft, new byte[] {90});
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(player, draft));
        var restarted = new PlayerStateStore(new PlayerStateFileStore(directory), "program", draft, saved);
        assertArrayEquals(new byte[] {1}, restarted.get(player, draft));
    }

    @Test void capturedLegacyIsImmutableAndFileStillWinsOverInvalidStaleData() {
        Map<NamespacedKey, byte[]> pdc = new HashMap<>(); pdc.put(draft, new byte[] {1});
        var player = player(pdc); var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "program", draft, saved);
        var captured = store.capture(player, 8); pdc.put(draft, new byte[] {9});
        assertArrayEquals(new byte[] {1}, store.get(captured, draft, (bytes, owner) -> bytes));
        store.set(captured, draft, new byte[] {2});
        pdc.put(draft, new byte[9]);
        assertArrayEquals(new byte[] {2}, store.get(store.capture(player, 8), draft, (bytes, owner) -> bytes));
    }

    @Test void invalidLegacyCaptureCannotImportAndSnapshotCannotCrossStoreBoundaries() {
        var player = player(Map.of(draft, new byte[9]));
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "program", draft);
        var snapshot = store.capture(player, 8);
        assertEquals(0, snapshot.bytes());
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(snapshot, draft, (bytes, owner) -> bytes));
        assertFalse(Files.exists(files.path(owner, "program")));
        var other = new PlayerStateStore(files, "laboratory", draft);
        assertThrows(IllegalArgumentException.class, () -> other.get(snapshot, draft, (bytes, owner) -> bytes));
    }

    @Test void snapshotMutationReadsLatestFileAndDoesNotRewriteAnUnchangedValue() throws IOException {
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            writes.incrementAndGet();
        });
        var store = new PlayerStateStore(files, "program", draft);
        var snapshot = store.capture(player(Map.of(draft, new byte[] {1})), 8);
        files.save(owner, "program", Map.of("draft", new byte[] {5}));
        assertEquals(Integer.valueOf(6), store.<Integer>update(snapshot, draft, (bytes, owner) -> (int) bytes[0], value -> value + 1,
                value -> new byte[] {value.byteValue()}));
        assertEquals(Integer.valueOf(6), store.<Integer>update(snapshot, draft, (bytes, owner) -> (int) bytes[0], value -> value,
                value -> new byte[] {value.byteValue()}));
        assertEquals(2, writes.get());
    }

    @Test void wronglyTypedLegacyPdcDoesNotBlockAuthoritativeFileOrBecomeProtocolRejection() throws IOException {
        var badPdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PersistentDataContainer.class}, (proxy, method, args) -> {
                    throw new IllegalArgumentException("The found tag cannot store byte[]");
                });
        var player = (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "getPersistentDataContainer" -> badPdc;
                    default -> throw new AssertionError("Unexpected player access");
                });
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "program", draft);
        var snapshot = store.capture(player, 8);
        assertThrows(PlayerStateStore.UnavailableException.class,
                () -> store.get(snapshot, draft, (bytes, owner) -> bytes));
        assertFalse(Files.exists(files.path(owner, "program")));
        files.save(owner, "program", Map.of("draft", new byte[] {7}));
        assertArrayEquals(new byte[] {7}, store.get(store.capture(player, 8), draft, (bytes, owner) -> bytes));
    }

    @Test void exactFieldAllowlistAppliesToAuthoritativeReadsAndSnapshotWrites() throws IOException {
        var files = new PlayerStateFileStore(directory);
        var store = new PlayerStateStore(files, "program", draft, saved);
        var player = player(Map.of(draft, new byte[] {90}));
        var snapshot = store.capture(player, 8);
        files.save(owner, "program", Map.of("draft", new byte[] {1}, "future-field", new byte[] {2}));
        byte[] original = Files.readAllBytes(files.path(owner, "program"));
        var failure = assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(player, draft));
        assertEquals("Unknown fields in player state; explicit migration required", failure.getCause().getMessage());
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(snapshot));
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.get(snapshot, draft, (bytes, id) -> bytes));
        assertThrows(PlayerStateStore.UnavailableException.class, () -> store.set(player, draft, new byte[] {3}));
        for (String unknown : new String[] {null, "Draft", "stargenesis:draft", "future-field"}) {
            Map<String, byte[]> changes = new HashMap<>(); changes.put(unknown, new byte[] {4});
            var invalid = assertThrows(IllegalArgumentException.class, () -> store.set(snapshot, changes));
            assertEquals("Unregistered player state key", invalid.getMessage());
        }
        assertArrayEquals(original, Files.readAllBytes(files.path(owner, "program")));
        // An explicit migration may replace the whole record after retaining only registered fields.
        store.set(snapshot, Map.of("draft", new byte[] {5}));
        assertArrayEquals(new byte[] {5}, store.get(player, draft));
        assertArrayEquals(new byte[] {5}, store.get(snapshot).get("draft"));
    }

    @Test void fieldRegistrationRemainsBoundedAndNamespaceAwareAtThePlayerBoundary() {
        var files = new PlayerStateFileStore(directory);
        assertThrows(IllegalArgumentException.class, () -> new PlayerStateStore(files, "program"));
        assertThrows(IllegalArgumentException.class, () -> new PlayerStateStore(files, "program",
                draft, new NamespacedKey("other", "draft")));
        var keys = new NamespacedKey[PlayerStateFileStore.MAX_FIELDS];
        for (int index = 0; index < keys.length; index++) keys[index] = new NamespacedKey("stargenesis", "field-" + index);
        var store = new PlayerStateStore(files, "program", keys);
        var player = player(Map.of());
        var snapshot = store.capture(player, 8);
        Map<String, byte[]> fields = new HashMap<>();
        for (int index = 0; index < keys.length; index++) fields.put(keys[index].getKey(), new byte[] {(byte) index});
        store.set(snapshot, fields);
        for (int index = 0; index < keys.length; index++)
            assertArrayEquals(new byte[] {(byte) index}, store.get(player, keys[index]));
        assertThrows(IllegalArgumentException.class, () -> store.get(player, new NamespacedKey("other", "field-0")));
        var tooMany = java.util.Arrays.copyOf(keys, keys.length + 1);
        tooMany[keys.length] = new NamespacedKey("stargenesis", "field-extra");
        assertThrows(IllegalArgumentException.class, () -> new PlayerStateStore(files, "program", tooMany));
    }

    private Player player(Map<NamespacedKey, byte[]> legacy) {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PersistentDataContainer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        byte[] bytes = legacy.get(args[0]);
                        return bytes == null ? null : bytes.clone();
                    }
                    throw new AssertionError("PDC must only be read for migration: " + method.getName());
                });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "getPersistentDataContainer" -> pdc;
                    default -> throw new AssertionError("Unexpected player access: " + method.getName());
                });
    }
}
