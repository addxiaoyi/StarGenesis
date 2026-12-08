package dev.stargenesis.helstera;

import dev.stargenesis.integrations.EntityProjection;
import dev.stargenesis.integrations.LabProjectionSource;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Paper-only command/lifecycle host. The lab worker publishes immutable coordinates through a service. */
final class HelsteraProjectionController implements Listener, AutoCloseable {
    private final Plugin plugin;
    private final Server server;
    private final EntityProjection projection;
    private record Session(Player player, UUID world, RegisteredServiceProvider<LabProjectionSource> source) { }
    private final Map<UUID, Session> tracked = new HashMap<>();
    private final Set<UUID> reported = new HashSet<>();
    private BukkitTask task;
    private PluginCommand command;
    private CommandExecutor installedExecutor;
    private TabCompleter installedTabCompleter;
    private boolean closed, busy, started, listenersPending;

    HelsteraProjectionController(Plugin plugin, EntityProjection projection, BukkitTask task) {
        this.plugin = Objects.requireNonNull(plugin);
        this.server = Objects.requireNonNull(plugin.getServer());
        this.projection = Objects.requireNonNull(projection);
        this.task = Objects.requireNonNull(task);
    }

    HelsteraProjectionController(JavaPlugin plugin, HelsteraProjection projection) {
        this.plugin = Objects.requireNonNull(plugin); this.server = plugin.getServer();
        this.projection = Objects.requireNonNull(projection);
    }

    /** The owning plugin retains this instance before installing any callbacks. */
    void start() {
        if (started || closed) throw new IllegalStateException("Projection controller already started or closed");
        started = true;
        command = Objects.requireNonNull(((JavaPlugin) plugin).getCommand("genesisprojection"));
        installedExecutor = (sender, ignored, label, args) -> handle(sender, args);
        installedTabCompleter = (sender, ignored, label, args) -> hostAvailable() && args.length == 1
                && sender.hasPermission("stargenesis.projection")
                ? List.of("start", "stop", "status").stream().filter(s -> s.startsWith(args[0])).toList() : List.of();
        command.setExecutor(installedExecutor);
        command.setTabCompleter(installedTabCompleter);
        listenersPending = true;
        server.getPluginManager().registerEvents(this, plugin);
        task = Objects.requireNonNull(server.getScheduler().runTaskTimer(plugin, this::tick, 1, 2));
    }

    private boolean hostAvailable() {
        return !closed && plugin.isEnabled() && plugin.getServer() == server && server.isPrimaryThread()
                && "Paper".equals(server.getName()) && "1.21.11".equals(server.getMinecraftVersion());
    }

    private boolean current(Player player) {
        return hostAvailable() && player.isOnline() && server.getPlayer(player.getUniqueId()) == player;
    }

    private boolean allowed(Player player, UUID world) {
        return current(player) && player.hasPermission("stargenesis.projection")
                && player.getWorld().getUID().equals(world);
    }

    private RegisteredServiceProvider<LabProjectionSource> source() {
        var service = server.getServicesManager().getRegistration(LabProjectionSource.class);
        if (service == null || !service.getPlugin().isEnabled() || service.getProvider() == null)
            throw new IllegalStateException("Lab snapshot service is unavailable");
        return service;
    }

    private void requireCurrent(Session session) {
        if (!allowed(session.player(), session.world()) || source() != session.source()
                || !allowed(session.player(), session.world()))
            throw new IllegalStateException("Projection connection, authorization or snapshot service changed");
    }

    private void reply(Player player, UUID world, String message) {
        if (allowed(player, world)) player.sendMessage(message);
    }

    boolean handle(CommandSender sender, String[] args) {
        if (busy || !hostAvailable()) return true;
        if (!(sender instanceof Player player)) { sender.sendMessage("模型预览需要在线玩家。"); return true; }
        if (!current(player)) return true;
        if (!player.hasPermission("stargenesis.projection")) { player.sendMessage("缺少权限：stargenesis.projection"); return true; }
        UUID owner = player.getUniqueId(), world = player.getWorld().getUID();
        boolean starting = false;
        busy = true;
        try {
            if (args.length == 2 && args[0].equalsIgnoreCase("start")) {
                if (tracked.containsKey(owner)) {
                    reply(player, world, "请先停止当前模型预览，并等待清理完成。"); return true;
                }
                if (tracked.size() >= HelsteraProjection.MAX_SESSIONS)
                    throw new IllegalStateException("Projection session budget is full");
                var session = new Session(player, world, source());
                requireCurrent(session);
                var frame = session.source().getProvider().snapshot(owner)
                        .orElseThrow(() -> new IllegalStateException("No running lab snapshot"));
                var at = player.getLocation();
                var anchor = new EntityProjection.Anchor(at.getWorld().getUID(), at.getBlockX() + 0.5,
                        at.getBlockY() + 1, at.getBlockZ() + 0.5);
                requireCurrent(session);
                if (!anchor.world().equals(world)) throw new IllegalStateException("Projection anchor world changed");
                tracked.put(owner, session); // Keep cleanup ownership even when start/status throws after a side effect.
                starting = true;
                projection.start(owner, args[1], anchor, frame);
                requireCurrent(session);
                reply(player, world, "模型预览已开启；实验结束、退出或切换世界时自动清理。");
            } else if (args.length == 1 && args[0].equalsIgnoreCase("stop")) {
                stop(owner);
                reply(player, world, "模型预览已停止。");
            } else if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
                String message = projection.status(owner).map(status -> "模型预览：" + status.modelId()
                        + " | step=" + status.tick() + " | instances=" + status.instances()
                        + " | cleanupPending=" + status.cleanupPending()).orElse("当前没有模型预览。");
                reply(player, world, message);
            } else reply(player, world, "/genesisprojection start <已加载模型ID> | stop | status");
        } catch (RuntimeException | LinkageError failure) {
            if (starting) stopAfterFailure(owner, failure);
            reply(player, world, "模型预览未完成，请稍后重试或联系管理员。");
        } finally {
            discardIfAbsent(owner);
            busy = false;
        }
        return true;
    }

    void tick() {
        if (busy || !hostAvailable()) return;
        busy = true;
        try {
            for (var entry : List.copyOf(tracked.entrySet())) {
                if (!hostAvailable()) break;
                UUID owner = entry.getKey(); Session session = entry.getValue();
                try {
                    requireCurrent(session);
                    var frame = session.source().getProvider().snapshot(owner);
                    requireCurrent(session);
                    if (frame.isEmpty()) stop(owner);
                    else {
                        projection.update(owner, frame.orElseThrow());
                        requireCurrent(session);
                    }
                } catch (RuntimeException | LinkageError failure) {
                    stopAfterFailure(owner, failure);
                } finally { discardIfAbsent(owner); }
            }
        } finally { busy = false; }
    }

    private void report(UUID owner, Throwable failure) {
        if (tracked.containsKey(owner) && reported.add(owner))
            plugin.getLogger().warning("Projection cleanup pending for " + owner + ": " + failure.getClass().getSimpleName());
    }

    private void stopAfterFailure(UUID owner, Throwable failure) {
        try { stop(owner); }
        catch (RuntimeException | LinkageError cleanup) {
            if (failure != cleanup) failure.addSuppressed(cleanup);
            report(owner, failure);
        }
    }

    private void discardIfAbsent(UUID owner) {
        if (!tracked.containsKey(owner)) return;
        try {
            if (projection.status(owner).isEmpty()) { tracked.remove(owner); reported.remove(owner); }
        } catch (RuntimeException | LinkageError failure) { report(owner, failure); }
    }

    private void stop(UUID owner) {
        if (!tracked.containsKey(owner)) return;
        projection.stop(owner);
        tracked.remove(owner); reported.remove(owner);
    }

    private void stopFromEvent(UUID owner) {
        try { stop(owner); }
        catch (RuntimeException | LinkageError failure) { report(owner, failure); }
        finally { discardIfAbsent(owner); }
    }

    private void stopPlayer(Player player) {
        var session = tracked.get(player.getUniqueId());
        if (session != null && session.player() == player) stopFromEvent(player.getUniqueId());
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { stopPlayer(event.getPlayer()); }
    @EventHandler public void onWorldChange(PlayerChangedWorldEvent event) { stopPlayer(event.getPlayer()); }
    @EventHandler(ignoreCancelled = true) public void onWorldUnload(WorldUnloadEvent event) {
        for (var entry : List.copyOf(tracked.entrySet())) {
            if (!entry.getValue().world().equals(event.getWorld().getUID())) continue;
            stopFromEvent(entry.getKey());
            if (tracked.containsKey(entry.getKey())) event.setCancelled(true);
        }
    }

    @Override public void close() {
        closed = true;
        Throwable failure = null;
        try { if (task != null) { task.cancel(); task = null; } }
        catch (RuntimeException | LinkageError next) { failure = next; }
        try { projection.close(); tracked.clear(); reported.clear(); }
        catch (RuntimeException | LinkageError next) {
            if (failure == null) failure = next;
            else if (failure != next) failure.addSuppressed(next);
        }
        try {
            if (listenersPending) { org.bukkit.event.HandlerList.unregisterAll(this); listenersPending = false; }
        } catch (RuntimeException | LinkageError next) {
            if (failure == null) failure = next;
            else if (failure != next) failure.addSuppressed(next);
        }
        try {
            if (command != null && installedExecutor != null && command.getExecutor() == installedExecutor)
                command.setExecutor(null);
            installedExecutor = null;
        } catch (RuntimeException | LinkageError next) {
            if (failure == null) failure = next;
            else if (failure != next) failure.addSuppressed(next);
        }
        try {
            if (command != null && installedTabCompleter != null && command.getTabCompleter() == installedTabCompleter)
                command.setTabCompleter(null);
            installedTabCompleter = null;
        } catch (RuntimeException | LinkageError next) {
            if (failure == null) failure = next;
            else if (failure != next) failure.addSuppressed(next);
        }
        if (installedExecutor == null && installedTabCompleter == null) command = null;
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof LinkageError linkage) throw linkage;
    }
}
