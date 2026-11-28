package dev.stargenesis.paper.integration;

import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.function.Supplier;

/** One synchronous query's connection and permission observations; invalidation is permanent. */
final class CatalogCommandAccess {
    private final CommandSender sender;
    private final String permission;
    private final Plugin plugin;
    private final Server server;
    private boolean invalid;

    static CatalogCommandAccess begin(CommandSender sender, String permission, Plugin plugin) {
        try {
            var access = new CatalogCommandAccess(sender, permission, plugin);
            if (!access.context()) return null;
            if (access.allowed()) return access;
            // A denial contains no provider data, but still belongs to the original connection.
            if (access.context()) access.deliver("StarGenesis: permission denied (" + permission + ")");
        } catch (RuntimeException | LinkageError unavailable) { }
        return null;
    }

    private CatalogCommandAccess(CommandSender sender, String permission, Plugin plugin) {
        this.sender = sender; this.permission = permission; this.plugin = plugin;
        server = plugin != null ? plugin.getServer() : sender instanceof Player ? sender.getServer() : null;
    }

    private boolean context() {
        if (plugin != null && (!plugin.isEnabled() || plugin.getServer() != server || sender.getServer() != server)) return false;
        if (sender instanceof Player player)
            return server != null && player.getServer() == server && server.isOwnedByCurrentRegion(player)
                    && player.isOnline() && server.getPlayer(player.getUniqueId()) == player;
        return true;
    }

    private boolean allowed() {
        if (invalid) return false;
        try {
            if (context() && sender.hasPermission(permission) && context()) return true;
        } catch (RuntimeException | LinkageError unavailable) { }
        invalid = true;
        return false;
    }

    <T> T read(Supplier<T> operation) {
        if (!allowed()) throw new IllegalStateException("Catalog query authorization changed");
        T result = operation.get();
        if (!allowed()) throw new IllegalStateException("Catalog query authorization changed");
        return result;
    }

    void send(String line) {
        if (allowed()) deliver(line);
    }

    private void deliver(String line) {
        try { sender.sendMessage(text(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }

    private static String text(String value) {
        var result = new StringBuilder();
        int count = 0;
        for (int offset = 0; offset < value.length();) {
            if (count++ == 511) { result.append('…'); break; }
            int point = value.codePointAt(offset); offset += Character.charCount(point);
            int type = Character.getType(point);
            result.appendCodePoint(Character.isISOControl(point) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || point == '§' ? ' ' : point);
        }
        return result.toString();
    }
}
