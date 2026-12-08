package dev.stargenesis.paper;

import dev.stargenesis.paper.runtime.CommandText;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

/** One root invocation; observed connection loss or delivery failure ends its output. */
final class GenesisCommandAccess {
    private final Plugin plugin;
    private final Server server;
    private final CommandSender sender;
    private final UUID owner;
    private final String[] permissions;
    private final BooleanSupplier active;
    private boolean invalid, denied;

    static GenesisCommandAccess begin(Plugin plugin, BooleanSupplier active, CommandSender sender, boolean denial, String... permissions) {
        try {
            var access = new GenesisCommandAccess(plugin, active, sender, permissions);
            if (!access.context()) return null;
            if (access.allowed()) return access;
            if (denial && access.denied && access.context()) access.deliver("StarGenesis: permission denied (" + String.join(" or ", permissions) + ")");
        } catch (RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private GenesisCommandAccess(Plugin plugin, BooleanSupplier active, CommandSender sender, String[] permissions) {
        this.plugin = plugin; this.sender = sender; this.permissions = permissions.clone();
        this.active = active;
        server = plugin.getServer(); owner = sender instanceof Player player ? player.getUniqueId() : null;
    }

    private boolean context() {
        if (!active.getAsBoolean() || server == null || !plugin.isEnabled() || plugin.getServer() != server) return false;
        if (sender instanceof Player player)
            return server.isOwnedByCurrentRegion(player) && player.getServer() == server && owner.equals(player.getUniqueId())
                    && player.isOnline() && server.getPlayer(owner) == player;
        if (sender.getServer() != server) return false;
        if (sender instanceof RemoteConsoleCommandSender) return true;
        return sender == server.getConsoleSender() ? server.isGlobalTickThread() : server.isPrimaryThread();
    }

    boolean allowed() {
        if (invalid) return false;
        try {
            if (context()) {
                boolean granted = permissions.length == 0;
                for (String permission : permissions) granted |= sender.hasPermission(permission);
                if (context()) {
                    if (granted) return true;
                    denied = true;
                }
            }
        } catch (RuntimeException | LinkageError unavailable) { }
        invalid = true; return false;
    }

    boolean permits(String permission) {
        if (!allowed()) return false;
        try { boolean granted = sender.hasPermission(permission); return allowed() && granted; }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; return false; }
    }

    boolean current() {
        if (invalid) return false;
        try { if (context()) return true; }
        catch (RuntimeException | LinkageError unavailable) { }
        invalid = true;
        return false;
    }

    void cancel() { invalid = true; }

    <T> T read(Supplier<T> operation) {
        if (!allowed()) throw new IllegalStateException("Command context changed");
        T value = operation.get();
        if (!allowed()) throw new IllegalStateException("Command context changed");
        return value;
    }

    void send(String line) { if (allowed()) deliver(line); }
    private void deliver(String line) {
        try { sender.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }
}
