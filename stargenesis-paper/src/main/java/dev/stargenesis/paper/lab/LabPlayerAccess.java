package dev.stargenesis.paper.lab;

import dev.stargenesis.paper.runtime.CommandText;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Original player context for a lab request and its region-owned display. */
final class LabPlayerAccess {
    private final Plugin plugin;
    private final Server server;
    final Player player;
    final UUID owner;
    final EntityScheduler scheduler;
    private final BooleanSupplier active;
    private final LongSupplier clock;
    private final long receivedAt, waitNanos, startNanos;
    private final AtomicBoolean requested = new AtomicBoolean(), invoked = new AtomicBoolean(), cancelled = new AtomicBoolean();
    private final AtomicReference<ScheduledTask> task = new AtomicReference<>();
    private final CompletableFuture<Boolean> result = new CompletableFuture<>();
    private boolean responseFailed;

    static LabPlayerAccess capture(Plugin plugin, Player player, BooleanSupplier active,
                                   Duration wait, Duration start, LongSupplier clock) {
        try { return new LabPlayerAccess(plugin, player, active, wait, start, clock); }
        catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    private LabPlayerAccess(Plugin plugin, Player player, BooleanSupplier active, Duration wait, Duration start, LongSupplier clock) {
        this.plugin = plugin; this.player = player; this.active = active; this.clock = clock;
        server = plugin.getServer(); owner = player.getUniqueId(); receivedAt = clock.getAsLong();
        waitNanos = wait.toNanos(); startNanos = start.toNanos();
        if (waitNanos <= 0 || startNanos <= 0 || !context()) throw new IllegalArgumentException("Invalid lab player context");
        scheduler = player.getScheduler();
        if (scheduler == null || !context()) throw new IllegalArgumentException("Unavailable lab player scheduler");
    }

    private boolean context() {
        return active.getAsBoolean() && plugin.isEnabled() && plugin.getServer() == server && server != null
                && server.isOwnedByCurrentRegion(player) && player.getServer() == server
                && owner.equals(player.getUniqueId()) && player.isOnline() && server.getPlayer(owner) == player;
    }

    boolean allowed() {
        try { return context() && player.hasPermission("stargenesis.lab") && context(); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    void denied() {
        try { if (context()) deliver("StarGenesis: permission denied (stargenesis.lab)"); }
        catch (RuntimeException | LinkageError unavailable) { }
    }

    void send(String line) {
        if (responseFailed) return;
        if (!allowed()) { responseFailed = true; return; }
        deliver(line);
    }

    private void deliver(String line) {
        try { player.sendMessage(CommandText.plainLine(line)); }
        catch (RuntimeException | LinkageError unavailable) { responseFailed = true; }
    }

    private long remaining() { return startNanos - (clock.getAsLong() - receivedAt); }
    private boolean ready(BooleanSupplier current) {
        return !cancelled.get() && active.getAsBoolean() && plugin.isEnabled() && plugin.getServer() == server
                && current.getAsBoolean() && remaining() > 0;
    }

    /** Only the worker waits. The callback may inspect Player state only on its original region. */
    boolean authorize(BooleanSupplier current) {
        if (!requested.compareAndSet(false, true)) return false;
        try {
            if (!ready(current)) return false;
            var scheduled = scheduler.run(plugin, ignored -> {
                if (!invoked.compareAndSet(false, true)) return;
                try { result.complete(ready(current) && allowed() && ready(current)); }
                catch (RuntimeException | LinkageError unavailable) { result.complete(false); }
            }, this::cancel);
            if (scheduled == null) return false;
            task.set(scheduled);
            if (!ready(current)) return false;
            return result.get(Math.max(0, Math.min(waitNanos, remaining())), TimeUnit.NANOSECONDS) && ready(current);
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | RuntimeException | LinkageError unavailable) { return false; }
        finally { cancel(); }
    }

    void cancel() {
        cancelled.set(true); result.complete(false);
        var scheduled = task.getAndSet(null);
        if (scheduled != null) try { scheduled.cancel(); } catch (RuntimeException | LinkageError unavailable) { }
    }
}
