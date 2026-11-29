package dev.stargenesis.paper.runtime;

import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** One connection's command permission snapshot, obtained on its owning region immediately before work. */
public final class PlayerCommandAccess {
    private final Plugin plugin;
    private final Server server;
    private final Player player;
    private final Connection connection;
    private final Predicate<Connection> current;
    private final EntityScheduler scheduler;
    private final List<String> permissions;
    private final long capturedAt, permissionNanos, queueNanos;
    private final LongSupplier clock;
    private final AtomicBoolean invoked = new AtomicBoolean(), retired = new AtomicBoolean(), requested = new AtomicBoolean();
    private final AtomicReference<ScheduledTask> task = new AtomicReference<>();
    private final CompletableFuture<Boolean> result = new CompletableFuture<>();

    public static PlayerCommandAccess capture(Plugin plugin, Player player, Connection connection,
                                     Predicate<Connection> current, List<String> permissions) {
        return capture(plugin, player, connection, current, permissions, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    public static PlayerCommandAccess capture(Plugin plugin, Player player, Connection connection, Predicate<Connection> current,
                                     List<String> permissions, Duration permissionWait, Duration queueWait, LongSupplier clock) {
        try { return new PlayerCommandAccess(plugin, player, connection, current, permissions, permissionWait, queueWait, clock); }
        catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    private PlayerCommandAccess(Plugin plugin, Player player, Connection connection, Predicate<Connection> current,
                               List<String> permissions, Duration permissionWait, Duration queueWait, LongSupplier clock) {
        this.plugin = plugin; server = plugin.getServer(); this.player = player;
        this.connection = connection; this.current = current; this.permissions = List.copyOf(permissions); this.clock = clock;
        permissionNanos = permissionWait.toNanos(); queueNanos = queueWait.toNanos(); capturedAt = clock.getAsLong();
        if (this.permissions.isEmpty() || this.permissions.stream().anyMatch(String::isBlank) || permissionNanos <= 0 || queueNanos <= 0 || !context()) throw new IllegalArgumentException("Invalid player command context");
        scheduler = player.getScheduler();
        if (scheduler == null || !context()) throw new IllegalArgumentException("Unavailable player command scheduler");
    }

    private boolean available() { return plugin.isEnabled() && plugin.getServer() == server && current.test(connection); }

    private boolean context() {
        return connection != null && available() && server.isOwnedByCurrentRegion(player)
                && connection.player().equals(player.getUniqueId()) && player.isOnline()
                && server.getPlayer(connection.player()) == player;
    }

    public boolean authorized() { return authorized(null); }

    /** Also used for optional management-only help, while retaining every required command permission. */
    public boolean authorized(String additionalPermission) {
        try {
            if (!context()) return false;
            for (String permission : permissions) if (!player.hasPermission(permission)) return false;
            if (additionalPermission != null && !permissions.contains(additionalPermission)
                    && !player.hasPermission(additionalPermission)) return false;
            return context();
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    public void denied() {
        try { if (context()) player.sendMessage("StarGenesis: permission denied (" + permissions.getLast() + ")"); }
        catch (RuntimeException | LinkageError unavailable) { }
    }

    public void send(List<String> lines) {
        for (String line : lines) {
            if (!authorized()) return;
            try { player.sendMessage(line); }
            catch (RuntimeException | LinkageError unavailable) { return; }
        }
    }

    private long remaining() { return queueNanos - (clock.getAsLong() - capturedAt); }
    private boolean ready() { return !retired.get() && remaining() > 0 && available(); }

    public boolean authorize() {
        if (!requested.compareAndSet(false, true)) return false;
        try {
            if (!ready()) return false;
            var scheduled = scheduler.run(plugin, ignored -> grant(), this::cancel);
            if (scheduled == null) return false;
            task.set(scheduled);
            if (!ready()) return false;
            return result.get(Math.max(0, Math.min(permissionNanos, remaining())), TimeUnit.NANOSECONDS) && ready();
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        catch (ExecutionException | TimeoutException | RuntimeException | LinkageError unavailable) { return false; }
        finally { cancel(); }
    }

    private void grant() {
        if (!invoked.compareAndSet(false, true)) return;
        try { result.complete(ready() && authorized() && ready()); }
        catch (RuntimeException | LinkageError unavailable) { result.complete(false); }
        catch (Error fatal) { result.completeExceptionally(fatal); throw fatal; }
    }

    public void cancel() {
        retired.set(true); result.complete(false);
        var scheduled = task.get(); if (scheduled != null) cancel(scheduled);
    }

    /** Reply failures cannot replay storage. Authorization is checked separately before every line. */
    public void respond(List<String> lines) {
        var delivered = new AtomicBoolean();
        var responseRetired = new AtomicBoolean();
        try {
            if (!available()) return;
            var scheduled = scheduler.run(plugin, ignored -> {
                if (!delivered.compareAndSet(false, true) || responseRetired.get()) return;
                for (String line : lines) {
                    if (responseRetired.get() || !authorized()) return;
                    try { player.sendMessage(line); }
                    catch (RuntimeException | LinkageError unavailable) { return; }
                }
            }, () -> responseRetired.set(true));
            if (scheduled != null && (responseRetired.get() || !available())) cancel(scheduled);
            if (scheduled == null) responseRetired.set(true);
        } catch (RuntimeException | LinkageError unavailable) { responseRetired.set(true); }
    }

    private static void cancel(ScheduledTask task) {
        try { task.cancel(); } catch (RuntimeException | LinkageError ignored) { }
    }
}
