package dev.stargenesis.paper.textfx;

import dev.stargenesis.paper.runtime.CommandText;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class TextEffectsCommandAccess {
    private final Plugin host;
    private final Server server;
    private final CommandSender sender;
    private final BooleanSupplier active;
    private final BooleanSupplier authorized;
    private final UUID viewer;
    private boolean invalid, validating;

    static TextEffectsCommandAccess begin(Plugin host, CommandSender sender, BooleanSupplier active) {
        return begin(host, sender, active, () -> sender.hasPermission("stargenesis.textfx"));
    }

    static TextEffectsCommandAccess begin(Plugin host, CommandSender sender, BooleanSupplier active, BooleanSupplier authorized) {
        try {
            var access = new TextEffectsCommandAccess(host, sender, active, authorized);
            return access.allowed() ? access : null;
        } catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    private TextEffectsCommandAccess(Plugin host, CommandSender sender, BooleanSupplier active, BooleanSupplier authorized) {
        this.host = host;
        this.sender = sender;
        this.active = active;
        this.authorized = authorized;
        server = host.getServer();
        if (!active.getAsBoolean() || server == null || !host.isEnabled() || host.getServer() != server
                || sender.getServer() != server) throw new IllegalStateException("Text effect command is unavailable");
        if (sender instanceof Player player) {
            if (!server.isOwnedByCurrentRegion(player)) throw new IllegalStateException("Player region is not owned");
            viewer = player.getUniqueId();
        } else viewer = null;
    }

    Server server() { return server; }
    UUID viewer() { return viewer; }

    private boolean context() {
        if (!active.getAsBoolean() || !host.isEnabled() || host.getServer() != server
                || server == null || sender.getServer() != server) return false;
        if (sender instanceof Player player)
            return server.isOwnedByCurrentRegion(player) && viewer.equals(player.getUniqueId())
                    && player.isOnline() && server.getPlayer(viewer) == player && active.getAsBoolean();
        return active.getAsBoolean();
    }

    boolean allowed() {
        if (invalid) return false;
        try {
            if (context() && authorized.getAsBoolean() && context()) return true;
        } catch (RuntimeException | LinkageError unavailable) { }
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

    boolean validate(Runnable verification) {
        if (!allowed()) return false;
        validating = true;
        try { verification.run(); return current(); }
        finally { validating = false; }
    }

    <T> T read(Supplier<T> operation) {
        if (!(validating ? current() : allowed())) throw new IllegalStateException("Text effect command authorization changed");
        T result = operation.get();
        if (!(validating ? current() : allowed())) throw new IllegalStateException("Text effect command authorization changed");
        return result;
    }

    void send(String line) {
        if (!allowed()) return;
        try { sender.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }

    void send(String line, Runnable verification) {
        if (!validate(verification)) return;
        try { sender.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; }
    }

    boolean send(Component component, Runnable verification) {
        if (!(sender instanceof Player player) || !validate(verification)) return false;
        try { player.sendMessage(component); return current(); }
        catch (RuntimeException | LinkageError unavailable) { invalid = true; return false; }
    }
}
