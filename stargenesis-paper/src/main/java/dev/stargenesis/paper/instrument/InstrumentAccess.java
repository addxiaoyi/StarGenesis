package dev.stargenesis.paper.instrument;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.BooleanSupplier;

final class InstrumentAccess {
    static final String PERMISSION = "stargenesis.instruments";
    static final String PROVIDER_PERMISSION = "qlinstruments.use";
    private final Plugin plugin;
    private final Server server;
    private final Player player;
    private final UUID playerId;
    private final BooleanSupplier closed;
    private boolean invalid;

    InstrumentAccess(Plugin plugin, Player player, BooleanSupplier closed) {
        this.plugin = plugin;
        this.player = player;
        this.closed = closed;
        server = plugin.getServer();
        if (closed.getAsBoolean() || !plugin.isEnabled() || plugin.getServer() != server
                || player.getServer() != server || !server.isOwnedByCurrentRegion(player))
            throw new IllegalStateException("Unavailable player region");
        playerId = player.getUniqueId();
        requireConnected();
    }

    UUID playerId() { return playerId; }

    void requireConnected() {
        if (invalid) throw new IllegalStateException("Instrument access is no longer valid");
        try {
            if (closed.getAsBoolean() || !plugin.isEnabled() || plugin.getServer() != server
                    || player.getServer() != server || !server.isOwnedByCurrentRegion(player)
                    || !player.isOnline() || !playerId.equals(player.getUniqueId())
                    || server.getPlayer(playerId) != player || closed.getAsBoolean())
                throw new IllegalStateException("Player connection changed");
        } catch (RuntimeException | LinkageError unavailable) {
            invalid = true;
            throw unavailable;
        }
    }

    boolean allowed() {
        try {
            requireConnected();
            boolean allowed = player.hasPermission(PERMISSION);
            requireConnected();
            if (!allowed) return false;
            allowed = player.hasPermission(PROVIDER_PERMISSION);
            requireConnected();
            return allowed;
        } catch (RuntimeException | LinkageError unavailable) {
            invalid = true;
            throw unavailable;
        }
    }

    void require() {
        if (!allowed()) {
            invalid = true;
            throw new SecurityException("Instrument permission denied");
        }
    }

    void denied() {
        try {
            requireConnected();
            player.sendMessage("StarGenesis: permission denied (required: " + PERMISSION + " + " + PROVIDER_PERMISSION + ")");
            requireConnected();
        } catch (RuntimeException | LinkageError unavailable) {
            invalid = true;
            throw unavailable;
        }
    }

    void send(String text) {
        try {
            require();
            player.sendMessage(text);
            require();
        } catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }
}
