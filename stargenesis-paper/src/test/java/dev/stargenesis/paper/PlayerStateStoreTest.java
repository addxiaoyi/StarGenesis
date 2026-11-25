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
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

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
