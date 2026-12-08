package dev.stargenesis.paper.cookery;

import dev.stargenesis.paper.runtime.CommandText;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class CookeryCommandAccess {
    private final Plugin host;
    private final CommandSender sender;
    private final BooleanSupplier active;
    private final Server server;
    private final UUID playerId;
    private final boolean trusted;
    private boolean invalid, validating, finishing;

    static CookeryCommandAccess begin(Plugin host, CommandSender sender, BooleanSupplier active) {
        try {
            var access = new CookeryCommandAccess(host, Objects.requireNonNull(sender), active, false);
            return access.allowed() ? access : null;
        } catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    static CookeryCommandAccess trusted(Plugin host, BooleanSupplier active) {
        var access = new CookeryCommandAccess(host, null, active, true);
        if (!access.allowed()) throw new IllegalStateException("Cookery trusted read context is unavailable");
        return access;
    }

    private CookeryCommandAccess(Plugin host, CommandSender sender, BooleanSupplier active, boolean trusted) {
        this.host = Objects.requireNonNull(host);
        this.sender = sender;
        this.active = Objects.requireNonNull(active);
        this.trusted = trusted;
        server = host.getServer();
        if (!contextBase()) throw new IllegalStateException("Cookery requires Paper 1.21.11 primary thread");
        if (sender instanceof Player player) {
            if (!server.isOwnedByCurrentRegion(player)) throw new IllegalStateException("Player region is not owned");
            playerId = player.getUniqueId();
            if (playerId == null) throw new IllegalStateException("Player identity is unavailable");
        } else playerId = null;
    }

    Server server() { return server; }

    private boolean contextBase() {
        return active.getAsBoolean() && server != null && host.isEnabled() && host.getServer() == server
                && (trusted || sender.getServer() == server) && server.isPrimaryThread() && "Paper".equals(server.getName())
                && "1.21.11".equals(server.getMinecraftVersion()) && active.getAsBoolean();
    }

    private boolean context() {
        if (!contextBase()) return false;
        if (sender instanceof Player player)
            return server.isOwnedByCurrentRegion(player) && playerId.equals(player.getUniqueId())
                    && player.isOnline() && server.getPlayer(playerId) == player && contextBase();
        return true;
    }

    boolean allowed() {
        if (invalid) return false;
        try { if (context() && (trusted || sender.hasPermission("stargenesis.cookery")) && context()) return true; }
        catch (RuntimeException | LinkageError unavailable) { }
        invalid = true;
        return false;
    }

    private boolean current() {
        if (invalid) return false;
        try { if (context()) return true; }
        catch (RuntimeException | LinkageError unavailable) { }
        invalid = true;
        return false;
    }

    private boolean local() {
        return !invalid && active.getAsBoolean();
    }

    boolean finishing() { return finishing; }

    boolean validate(Runnable verification) {
        if (!allowed()) return false;
        validating = true;
        try {
            verification.run();
            if (!current()) return false;
            finishing = true;
            verification.run();
            return local();
        } finally { finishing = false; validating = false; }
    }

    <T> T read(Supplier<T> operation) {
        if (!(finishing ? local() : validating ? current() : allowed())) throw new IllegalStateException("Cookery authorization changed");
        T result = operation.get();
        if (!(finishing ? local() : validating ? current() : allowed())) throw new IllegalStateException("Cookery authorization changed");
        return result;
    }

    void send(String line) {
        if (trusted) throw new IllegalStateException("Trusted catalog access has no message recipient");
        if (!allowed()) return;
        try { sender.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }

    void send(String line, Runnable verification) {
        if (trusted) throw new IllegalStateException("Trusted catalog access has no message recipient");
        if (!validate(verification)) return;
        try { sender.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }
}
