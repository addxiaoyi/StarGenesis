package dev.stargenesis.paper.ecology;

import dev.stargenesis.paper.runtime.PersistentWorker;
import dev.stargenesis.paper.runtime.CommandText;
import dev.stargenesis.paper.runtime.PlayerCommandAccess;
import dev.stargenesis.paper.runtime.PlayerCommandQueue;
import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.logging.Level;

/** Paper/Folia command adapter for private, replayable ecology tanks. */
public final class EcologyController implements Listener, AutoCloseable {
    private static final int MAX_QUEUED_COMMANDS = 128;
    private final Plugin plugin;
    private final EcologyService service;
    private final PersistentWorker worker;
    private final PlayerCommandQueue commands;
    private final Duration permissionWait, queueWait;
    private final LongSupplier clock;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<PlayerCommandAccess> waiting = new AtomicReference<>();

    public EcologyController(JavaPlugin plugin, Path dataDirectory) throws IOException {
        this(plugin, PersistentWorker.commands("StarGenesis-Ecology", dataDirectory, MAX_QUEUED_COMMANDS), dataDirectory);
        try { plugin.getServer().getPluginManager().registerEvents(this, plugin); }
        catch (RuntimeException | Error failure) { close(); throw failure; }
    }

    private EcologyController(Plugin plugin, PersistentWorker worker, Path dataDirectory) throws IOException {
        this(plugin, worker, loadService(dataDirectory, worker));
    }

    EcologyController(Plugin plugin, PersistentWorker worker, EcologyService service) {
        this(plugin, worker, service, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    EcologyController(Plugin plugin, PersistentWorker worker, EcologyService service,
                      Duration permissionWait, Duration queueWait, LongSupplier clock) {
        this.plugin = plugin;
        this.worker = worker;
        this.service = service;
        this.permissionWait = permissionWait; this.queueWait = queueWait; this.clock = clock;
        // EcologyService keeps no per-connection world or selection; persistent tanks survive disconnects.
        commands = new PlayerCommandQueue(worker, ignored -> { }, ignored -> { });
        try { plugin.getServer().getOnlinePlayers().forEach(player -> commands.connected(player.getUniqueId())); }
        catch (RuntimeException | Error failure) { commands.close(); worker.close(); throw failure; }
    }

    private static EcologyService loadService(Path dataDirectory, PersistentWorker worker) throws IOException {
        try { return new EcologyService(new EcologyPersistence(dataDirectory)); }
        catch (IOException | RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    public boolean handle(Player player, String[] args) {
        Connection connection;
        try {
            if (closed.get() || !plugin.isEnabled() || !plugin.getServer().isOwnedByCurrentRegion(player)) return true;
            connection = commands.connection(player.getUniqueId());
        } catch (RuntimeException | LinkageError unavailable) { return true; }
        var access = PlayerCommandAccess.capture(plugin, player, connection, this::isCurrent,
                List.of("stargenesis.ecology"), permissionWait, queueWait, clock);
        if (access == null) return true;
        if (!access.authorized()) { access.denied(); return true; }
        String[] request = args.clone();
        try {
            commands.execute(connection, () -> execute(connection, access, request));
        } catch (RejectedExecutionException full) {
            access.send(List.of("生态命令队列已满或连接已失效，请稍后重试。"));
        }
        return true;
    }

    private void execute(Connection connection, PlayerCommandAccess access, String[] args) {
        boolean allowed;
        waiting.set(access);
        try { allowed = isCurrent(connection) && access.authorize() && isCurrent(connection); }
        finally { access.cancel(); waiting.compareAndSet(access, null); }
        if (!allowed) {
            if (isCurrent(connection)) access.respond(List.of("生态请求已失效，尚未执行；请重新提交原命令。"));
            return;
        }
        if (!isCurrent(connection)) return;
        UUID owner = connection.player();
        List<String> response;
        try {
            response = service.execute(owner, args);
        } catch (IOException failure) {
            plugin.getLogger().log(Level.SEVERE, "Ecology persistence failed for " + owner, failure);
            response = List.of("生态操作未完成，存档未能读写；请稍后重试。");
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            response = List.of(CommandText.plainLine("生态操作未完成：" + failure.getMessage()));
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Ecology operation failed for " + owner, failure);
            response = List.of("生态操作未完成；请联系管理员检查日志。");
        }
        if (isCurrent(connection)) access.respond(response);
    }

    private boolean isCurrent(Connection connection) { return !closed.get() && commands.isCurrent(connection); }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (closed.get()) return;
        try { commands.connected(event.getPlayer().getUniqueId()); }
        catch (RejectedExecutionException stopped) { }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { commands.disconnected(event.getPlayer().getUniqueId()); }

    @Override public void close() {
        closed.set(true);
        var access = waiting.get(); if (access != null) access.cancel();
        commands.close();
        worker.shutdown(plugin.getLogger(), "Ecology");
    }

    public boolean isStopped() { return worker.isStopped(); }
}
