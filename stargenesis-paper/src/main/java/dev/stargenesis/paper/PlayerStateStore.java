package dev.stargenesis.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;

/** Accessed only on the player's owning thread. Existing PDC bytes are a one-time import source. */
final class PlayerStateStore {
    private final PlayerStateFileStore files;
    private final String domain;
    private final List<NamespacedKey> keys;

    PlayerStateStore(PlayerStateFileStore files, String domain, NamespacedKey... keys) {
        this.files = files;
        this.domain = domain;
        this.keys = List.of(keys);
        if (this.keys.isEmpty() || this.keys.size() > PlayerStateFileStore.MAX_FIELDS
                || this.keys.stream().map(NamespacedKey::getKey).distinct().count() != this.keys.size())
            throw new IllegalArgumentException("Player state keys must be distinct and bounded");
    }

    byte[] get(Player player, NamespacedKey key) {
        requireKey(key);
        try { return load(player).get(key.getKey()); }
        catch (IOException failure) { throw unavailable(failure); }
    }

    /** Invalid persisted contents are a storage failure, not a rejection of the caller's new input. */
    <T> T get(Player player, NamespacedKey key, BiFunction<byte[], UUID, T> decoder) {
        byte[] encoded = get(player, key);
        if (encoded == null) return null;
        try { return decoder.apply(encoded, player.getUniqueId()); }
        catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new UnavailableException("无法保存或读取玩家状态（" + domain + "）：" + invalid.getMessage()
                    + "；请联系管理员检查存储", new IOException("Invalid saved checkpoint: " + key.getKey(), invalid));
        }
    }

    void set(Player player, NamespacedKey key, byte[] encoded) {
        set(player, Map.of(key, encoded));
    }

    /** Related saved designs and editor checkpoints commit together. */
    void set(Player player, Map<NamespacedKey, byte[]> changes) {
        changes.keySet().forEach(this::requireKey);
        try {
            Map<String, byte[]> updated = new HashMap<>(load(player));
            changes.forEach((key, value) -> updated.put(key.getKey(), value));
            files.save(player.getUniqueId(), domain, updated);
        } catch (IOException failure) { throw unavailable(failure); }
    }

    private Map<String, byte[]> load(Player player) throws IOException {
        var existing = files.load(player.getUniqueId(), domain);
        if (existing.isPresent()) {
            if (existing.get().keySet().stream().anyMatch(name -> keys.stream().noneMatch(key -> key.getKey().equals(name))))
                throw new IOException("Unknown fields in player state; explicit migration required");
            return existing.get();
        }
        Map<String, byte[]> imported = new HashMap<>();
        for (NamespacedKey key : keys) {
            byte[] encoded = player.getPersistentDataContainer().get(key, PersistentDataType.BYTE_ARRAY);
            if (encoded != null) imported.put(key.getKey(), encoded);
        }
        // Even an empty record prevents stale PDC values from being imported later.
        files.save(player.getUniqueId(), domain, imported);
        return imported;
    }

    private void requireKey(NamespacedKey key) {
        if (!keys.contains(key)) throw new IllegalArgumentException("Unregistered player state key");
    }

    private UnavailableException unavailable(IOException failure) {
        if (failure instanceof PlayerStateFileStore.CommitUncertainException)
            return new UnavailableException("玩家状态提交结果尚无法确认（" + domain
                    + "）；个人状态读写已暂停，请联系管理员检查存储并重启服务器", failure);
        return new UnavailableException("无法保存或读取玩家状态（" + domain + "）；请联系管理员检查存储", failure);
    }

    static String failureMessage(String prefix, Throwable failure) {
        if (failure instanceof UnavailableException
                && failure.getCause() instanceof PlayerStateFileStore.CommitUncertainException)
            return failure.getMessage();
        return prefix + failure.getMessage();
    }

    static final class UnavailableException extends IllegalStateException {
        UnavailableException(String message, IOException cause) { super(message, cause); }
    }
}
