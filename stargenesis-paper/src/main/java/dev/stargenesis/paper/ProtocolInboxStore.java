package dev.stargenesis.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;

final class ProtocolInboxStore {
    private final PlayerStateStore stateStore;
    private final NamespacedKey key;

    ProtocolInboxStore(JavaPlugin plugin, PlayerStateFileStore files) {
        key = new NamespacedKey(plugin, "protocol-inbox-v1");
        stateStore = new PlayerStateStore(files, "protocol-inbox", key);
    }

    ProtocolInboxCheckpoint load(Player player) {
        UUID owner = player.getUniqueId();
        ProtocolInboxCheckpoint checkpoint = stateStore.get(player, key, ProtocolInboxCheckpointCodec::decode);
        return checkpoint == null ? ProtocolInboxCheckpoint.empty(owner) : checkpoint;
    }

    void save(Player player, ProtocolInboxCheckpoint checkpoint) {
        if (!player.getUniqueId().equals(checkpoint.ownerId()))
            throw new IllegalArgumentException("Protocol inbox belongs to another player");
        stateStore.set(player, key,
                ProtocolInboxCheckpointCodec.encode(checkpoint));
    }

    ProtocolInboxCheckpoint clear(Player player) {
        ProtocolInboxCheckpoint current = load(player);
        ProtocolInboxCheckpoint updated = current.clearMessages();
        if (!updated.equals(current)) save(player, updated);
        return updated;
    }

    ProtocolInboxCheckpoint remove(Player player, ProtocolInboxEntry selected) {
        ProtocolInboxCheckpoint current = load(player);
        ProtocolInboxCheckpoint updated = current.remove(selected);
        if (!updated.equals(current)) save(player, updated);
        return updated;
    }

    boolean appendRelay(Player player, ProtocolInboxEntry entry, UUID messageId,
                        long expiresAtMillis, long nowMillis) {
        ProtocolInboxCheckpoint current = load(player);
        ProtocolInboxCheckpoint updated = current.appendRelay(entry, messageId, expiresAtMillis, nowMillis);
        if (!updated.equals(current)) save(player, updated);
        return updated.relayReceipts().containsKey(messageId);
    }
}
