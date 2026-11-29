package dev.stargenesis.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** Player access stays on its owning thread; captured legacy data may be used by a serialized storage worker. */
final class PlayerStateStore {
    private final PlayerStateFileStore files;
    private final String domain;
    private final List<NamespacedKey> keys;
    private final Set<String> fieldNames;

    PlayerStateStore(PlayerStateFileStore files, String domain, NamespacedKey... keys) {
        this.files = files;
        this.domain = domain;
        this.keys = List.of(keys);
        if (this.keys.isEmpty() || this.keys.size() > PlayerStateFileStore.MAX_FIELDS)
            throw new IllegalArgumentException("Player state keys must be distinct and bounded");
        Set<String> names = new HashSet<>();
        for (NamespacedKey key : this.keys) names.add(key.getKey());
        if (names.size() != this.keys.size())
            throw new IllegalArgumentException("Player state keys must be distinct and bounded");
        this.fieldNames = Set.copyOf(names);
    }

    byte[] get(Player player, NamespacedKey key) {
        requireKey(key);
        try { return load(player).get(key.getKey()); }
        catch (IOException failure) { throw unavailable(failure); }
    }

    /** Invalid persisted contents are a storage failure, not a rejection of the caller's new input. */
    <T> T get(Player player, NamespacedKey key, BiFunction<byte[], UUID, T> decoder) {
        return decode(get(player, key), player.getUniqueId(), key, decoder);
    }

    <T> T get(Snapshot snapshot, NamespacedKey key, BiFunction<byte[], UUID, T> decoder) {
        requireKey(key);
        try { return decode(load(snapshot).get(key.getKey()), snapshot.owner, key, decoder); }
        catch (IOException failure) { throw unavailable(failure); }
    }

    /** One authoritative read for domains with several legacy checkpoint keys. Caller serializes mutations. */
    Map<String, byte[]> get(Snapshot snapshot) {
        try { return Map.copyOf(load(snapshot)); }
        catch (IOException failure) { throw unavailable(failure); }
    }

    /** Commit fields already loaded by the same serial transaction, avoiding a second filesystem read. */
    void set(Snapshot snapshot, Map<String, byte[]> fields) {
        if (snapshot.store != this) throw new IllegalArgumentException("Player snapshot belongs to another store");
        if (!registeredFields(fields))
            throw new IllegalArgumentException("Unregistered player state key");
        try { files.save(snapshot.owner, domain, fields); }
        catch (IOException failure) { throw unavailable(failure); }
    }

    private <T> T decode(byte[] encoded, UUID owner, NamespacedKey key, BiFunction<byte[], UUID, T> decoder) {
        if (encoded == null) return null;
        try { return decoder.apply(encoded, owner); }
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

    void set(Snapshot snapshot, NamespacedKey key, byte[] encoded) {
        requireKey(key);
        try {
            Map<String, byte[]> updated = new HashMap<>(load(snapshot));
            updated.put(key.getKey(), encoded);
            files.save(snapshot.owner, domain, updated);
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** The caller serializes the entire read/change/save transaction, including other accesses to this domain. */
    <T> T update(Snapshot snapshot, NamespacedKey key, BiFunction<byte[], UUID, T> decoder,
                 UnaryOperator<T> change, Function<T, byte[]> encoder) {
        requireKey(key);
        try {
            Map<String, byte[]> fields = load(snapshot);
            T current = decode(fields.get(key.getKey()), snapshot.owner, key, decoder);
            T updated = java.util.Objects.requireNonNull(change.apply(current));
            if (!updated.equals(current)) {
                Map<String, byte[]> saved = new HashMap<>(fields);
                saved.put(key.getKey(), encoder.apply(updated));
                files.save(snapshot.owner, domain, saved);
            }
            return updated;
        } catch (IOException failure) { throw unavailable(failure); }
    }

    /** Call only on the player thread. Invalid stale PDC must not prevent reading an authoritative file. */
    Snapshot capture(Player player, int maximumFieldBytes) {
        if (maximumFieldBytes < 1 || maximumFieldBytes > PlayerStateFileStore.MAX_FIELD_BYTES)
            throw new IllegalArgumentException("Invalid legacy capture limit");
        Map<String, byte[]> captured = new HashMap<>();
        boolean invalid = false;
        long bytes = 0;
        for (NamespacedKey key : keys) {
            final byte[] value;
            try { value = player.getPersistentDataContainer().get(key, PersistentDataType.BYTE_ARRAY); }
            catch (IllegalArgumentException | ClassCastException wrongLegacyType) { invalid = true; continue; }
            if (value == null) continue;
            if (value.length < 1 || value.length > maximumFieldBytes) { invalid = true; continue; }
            bytes += value.length;
            if (bytes > PlayerStateFileStore.MAX_RECORD_BYTES) { invalid = true; continue; }
            captured.put(key.getKey(), value.clone());
        }
        return new Snapshot(this, player.getUniqueId(), invalid ? Map.of() : Map.copyOf(captured), invalid);
    }

    private Map<String, byte[]> load(Snapshot snapshot) throws IOException {
        if (snapshot.store != this) throw new IllegalArgumentException("Player snapshot belongs to another store");
        Map<String, byte[]> existing = loadExisting(snapshot.owner);
        if (existing != null) return existing;
        if (snapshot.invalidLegacy) throw new IOException("Invalid legacy player checkpoint",
                new IllegalArgumentException("Legacy player checkpoint exceeds its finite limits"));
        return importLegacy(snapshot.owner, snapshot.legacy);
    }

    private Map<String, byte[]> load(Player player) throws IOException {
        UUID owner = player.getUniqueId();
        Map<String, byte[]> existing = loadExisting(owner);
        if (existing != null) return existing;
        Map<String, byte[]> imported = new HashMap<>();
        try {
            for (NamespacedKey key : keys) {
                byte[] encoded = player.getPersistentDataContainer().get(key, PersistentDataType.BYTE_ARRAY);
                if (encoded != null) imported.put(key.getKey(), encoded);
            }
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid legacy player checkpoint", invalid); }
        return importLegacy(owner, imported);
    }

    private Map<String, byte[]> loadExisting(UUID owner) throws IOException {
        Map<String, byte[]> existing = files.load(owner, domain).orElse(null);
        if (existing != null && !registeredFields(existing))
            throw new IOException("Unknown fields in player state; explicit migration required");
        return existing;
    }

    private boolean registeredFields(Map<String, byte[]> fields) {
        for (String name : fields.keySet())
            if (name == null || !fieldNames.contains(name)) return false;
        return true;
    }

    private Map<String, byte[]> importLegacy(UUID owner, Map<String, byte[]> imported) throws IOException {
        // Even an empty record prevents stale PDC values from being imported later.
        files.save(owner, domain, imported);
        return imported;
    }

    static final class Snapshot {
        private final PlayerStateStore store;
        private final UUID owner;
        private final Map<String, byte[]> legacy;
        private final boolean invalidLegacy;

        private Snapshot(PlayerStateStore store, UUID owner, Map<String, byte[]> legacy, boolean invalidLegacy) {
            this.store = store; this.owner = owner; this.legacy = legacy; this.invalidLegacy = invalidLegacy;
        }

        UUID owner() { return owner; }
        int bytes() { return legacy.values().stream().mapToInt(value -> value.length).sum(); }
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
