package dev.stargenesis.paper.settlement;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Region-only submission permission. This is deliberately not a transaction authorizer. */
final class PlayerSettlementExecutionSession implements AutoCloseable {
    static final String PERMISSION = "stargenesis.settlement.execute";
    private final Plugin plugin;
    private final Server server;
    private final Player player;
    private final UUID actor;
    private final String permission;
    private final AtomicBoolean closed = new AtomicBoolean();

    PlayerSettlementExecutionSession(Plugin plugin, Player player) {
        this(plugin, player, PERMISSION);
    }

    PlayerSettlementExecutionSession(Plugin plugin, Player player, String permission) {
        this.plugin = Objects.requireNonNull(plugin);
        this.player = Objects.requireNonNull(player);
        this.permission = Objects.requireNonNull(permission);
        server = Objects.requireNonNull(plugin.getServer());
        requireContext();
        actor = Objects.requireNonNull(player.getUniqueId());
        requireAccess();
    }

    UUID actor() { return actor; }

    void requireAccess() {
        requireContext();
        requireSession();
        if (!player.hasPermission(permission)) throw new SecurityException("Settlement command permission denied");
        requireContext();
        requireSession();
    }

    private void requireContext() {
        if (closed.get() || !plugin.isEnabled() || plugin.getServer() != server || !server.isOwnedByCurrentRegion(player))
            throw new SecurityException("Settlement execution requires the active player's owning region");
    }

    private void requireSession() {
        if (!player.isOnline() || server.getPlayer(actor) != player)
            throw new SecurityException("Settlement execution session is no longer current");
    }

    @Override public void close() { closed.set(true); }
}
