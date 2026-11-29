package dev.stargenesis.paper.runtime;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One synchronous editor command; observed invalidation or delivery failure cannot be reversed. */
public final class EditorCommandAccess {
    private final Plugin plugin;
    private final Server server;
    private final Player player;
    private final UUID owner;
    private final String permission;
    private final BooleanSupplier active;
    private boolean invalid;

    public static EditorCommandAccess begin(Plugin plugin, Player player, String permission, BooleanSupplier active) {
        try {
            var access = new EditorCommandAccess(plugin, player, permission, active);
            if (!access.context()) return null;
            if (access.allowed()) return access;
            if (access.context()) access.deliver("StarGenesis: permission denied (" + permission + ")");
        } catch (RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private EditorCommandAccess(Plugin plugin, Player player, String permission, BooleanSupplier active) {
        this.plugin = plugin; server = plugin.getServer(); this.player = player; owner = player.getUniqueId();
        this.permission = permission; this.active = active;
    }

    private boolean context() {
        return active.getAsBoolean() && plugin.isEnabled() && server != null && plugin.getServer() == server
                && server.isOwnedByCurrentRegion(player) && player.getServer() == server
                && owner.equals(player.getUniqueId()) && player.isOnline() && server.getPlayer(owner) == player;
    }

    private boolean allowed() {
        if (invalid) return false;
        try { if (context() && player.hasPermission(permission) && context()) return true; }
        catch (RuntimeException | LinkageError unavailable) { }
        invalid = true;
        return false;
    }

    public UUID getUniqueId() { return owner; }

    public void sendMessage(String line) {
        if (allowed()) deliver(line);
    }

    private void deliver(String line) {
        try { player.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }
}
