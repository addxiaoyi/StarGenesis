package dev.stargenesis.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.function.UnaryOperator;

/** Worker-only transactions; capture is the sole method that accesses a player. */
final class ProtocolInboxStore {
    static final int MAX_LEGACY_BYTES = ProtocolInboxCheckpointCodec.MAX_ENCODED_BYTES;
    private final PlayerStateStore stateStore;
    private final NamespacedKey key;

    ProtocolInboxStore(JavaPlugin plugin, PlayerStateFileStore files) {
        this(new NamespacedKey(plugin, "protocol-inbox-v1"), files);
    }

    ProtocolInboxStore(NamespacedKey key, PlayerStateFileStore files) {
        this.key = key;
        stateStore = new PlayerStateStore(files, "protocol-inbox", key);
    }

    PlayerStateStore.Snapshot capture(Player player) { return stateStore.capture(player, MAX_LEGACY_BYTES); }

    ProtocolInboxCheckpoint load(PlayerStateStore.Snapshot snapshot) {
        ProtocolInboxCheckpoint checkpoint = stateStore.get(snapshot, key, ProtocolInboxCheckpointCodec::decode);
        return checkpoint == null ? ProtocolInboxCheckpoint.empty(snapshot.owner()) : checkpoint;
    }

    ProtocolInboxCheckpoint update(PlayerStateStore.Snapshot snapshot, UnaryOperator<ProtocolInboxCheckpoint> change) {
        return stateStore.update(snapshot, key, ProtocolInboxCheckpointCodec::decode, current -> {
            ProtocolInboxCheckpoint updated = change.apply(current == null ? ProtocolInboxCheckpoint.empty(snapshot.owner()) : current);
            if (!snapshot.owner().equals(updated.ownerId()))
                throw new IllegalArgumentException("Protocol inbox belongs to another player");
            return updated;
        }, ProtocolInboxCheckpointCodec::encode);
    }
}
