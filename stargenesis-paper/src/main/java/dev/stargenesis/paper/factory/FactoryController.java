package dev.stargenesis.paper.factory;

import dev.stargenesis.sim.FactoryReplay;
import dev.stargenesis.paper.runtime.CommandText;
import dev.stargenesis.paper.runtime.PersistentWorker;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.stream.Collectors;

/** Paper/Folia routing for worker-owned simulated organizations and factory matches. */
public final class FactoryController implements Listener, AutoCloseable {
    private static final int MAX_QUEUE = 128;
    private static final String PERMISSION = "stargenesis.factory", MANAGE = "stargenesis.factory.manage";
    private final Plugin plugin;
    private final FactoryService service;
    private final PersistentWorker worker;
    private final PlayerCommandQueue commands;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<PlayerCommandAccess> waiting = new AtomicReference<>();
    private final Duration permissionWait, queueWait;
    private final LongSupplier clock;

    public FactoryController(JavaPlugin plugin, Path directory) throws IOException {
        this(plugin, PersistentWorker.commands("StarGenesis-Factory", directory, MAX_QUEUE), directory);
        try { plugin.getServer().getPluginManager().registerEvents(this, plugin); }
        catch (RuntimeException | Error failure) { close(); throw failure; }
    }

    private FactoryController(Plugin plugin, PersistentWorker worker, Path directory) throws IOException {
        this(plugin, worker, loadService(directory, worker));
    }

    private static FactoryService loadService(Path directory, PersistentWorker worker) throws IOException {
        try { return new FactoryService(new FactoryPersistence(directory)); }
        catch (IOException | RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    FactoryController(Plugin plugin, PersistentWorker worker, FactoryService service) {
        this(plugin, worker, service, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    FactoryController(Plugin plugin, PersistentWorker worker, FactoryService service,
                      Duration permissionWait, Duration queueWait, LongSupplier clock) {
        this.plugin = plugin;
        this.worker = worker;
        this.service = service;
        this.permissionWait = permissionWait; this.queueWait = queueWait; this.clock = clock;
        try {
            commands = new PlayerCommandQueue(worker, service::disconnected, service::retainOnline);
            plugin.getServer().getOnlinePlayers().forEach(player -> commands.connected(player.getUniqueId()));
        } catch (RuntimeException | Error failure) { worker.close(); throw failure; }
    }

    public boolean handle(Player player, String[] args) {
        Connection connection;
        try {
            if (closed.get() || !plugin.isEnabled() || !plugin.getServer().isOwnedByCurrentRegion(player)) return true;
            connection = commands.connection(player.getUniqueId());
        } catch (RuntimeException | LinkageError unavailable) { return true; }
        var access = capture(player, connection, false);
        if (access == null) return true;
        if (!access.authorized()) { access.denied(); return true; }
        String[] request = args.clone();
        String operation = request.length == 0 ? "" : request[0];
        boolean manager = operation.equalsIgnoreCase("prune") || operation.equalsIgnoreCase("reset")
                || operation.equalsIgnoreCase("matches") && access.authorized(MANAGE);
        if (manager) {
            access = capture(player, connection, true);
            if (access == null) return true;
            if (!access.authorized()) { access.denied(); return true; }
        }
        if (operation.equalsIgnoreCase("invite")) return invite(player, connection, access, request);
        if (operation.equalsIgnoreCase("accept")) return accept(player, connection, access, request);
        if (operation.equalsIgnoreCase("start")) {
            var requestAccess = access;
            scheduleGlobal(connection, requestAccess, () -> {
                Map<UUID, Connection> online = onlineConnections();
                enqueue(connection, requestAccess, request, online, false);
            });
        } else enqueue(connection, access, request, Map.of(), manager);
        return true;
    }

    private PlayerCommandAccess capture(Player player, Connection connection, boolean manager) {
        return PlayerCommandAccess.capture(plugin, player, connection, this::isCurrent,
                manager ? List.of(PERMISSION, MANAGE) : List.of(PERMISSION), permissionWait, queueWait, clock);
    }

    private boolean isCurrent(Connection connection) { return !closed.get() && commands.isCurrent(connection); }

    private void enqueue(Connection connection, PlayerCommandAccess access, String[] request, Map<UUID, Connection> online, boolean manager) {
        UUID owner = connection.player();
        submit(connection, connection, access, () -> {
            Set<UUID> currentOnline = online.values().stream().filter(this::isCurrent)
                    .map(Connection::player).collect(Collectors.toUnmodifiableSet());
            List<String> lines = service.run(owner, request, currentOnline, manager);
            if (request.length > 0 && request[0].equalsIgnoreCase("start")) {
                try { broadcastMatch(service.current(owner)); }
                catch (IOException | RuntimeException failure) {
                    plugin.getLogger().log(Level.WARNING, "Factory saved successfully but start notification failed", failure);
                }
            }
            return lines;
        });
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (closed.get()) return;
        Player player = event.getPlayer();
        Connection connection;
        try { connection = commands.connected(player.getUniqueId()); }
        catch (RejectedExecutionException stopped) { return; }
        var access = capture(player, connection, false);
        if (access != null && access.authorized())
            enqueue(connection, access, new String[]{"restore"}, Map.of(), false);
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        UUID leaving = event.getPlayer().getUniqueId();
        commands.disconnected(leaving);
    }

    private boolean invite(Player inviter, Connection connection, PlayerCommandAccess access, String[] args) {
        if (args.length != 2) { access.send(List.of("用法：/genesis factory invite <online player>")); return true; }
        UUID owner = connection.player();
        String inviterName = inviter.getName();
        String invitedName = args[1];
        scheduleGlobal(connection, access, () -> {
            Player invited = plugin.getServer().getPlayerExact(invitedName);
            if (invited == null) { access.respond(List.of("受邀玩家须在线。")); return; }
            UUID invitedId = invited.getUniqueId();
            Connection other = commands.connection(invitedId);
            submit(connection, other, access, () -> {
                service.invite(owner, invitedId);
                send(other, invited, List.of(CommandText.plainLine(inviterName + " 邀请你组成模拟工厂组织。使用 /genesis factory accept。")));
                return List.of(CommandText.plainLine("已邀请 " + invitedName + " 加入双人模拟组织。"));
            });
        });
        return true;
    }

    private boolean accept(Player player, Connection connection, PlayerCommandAccess access, String[] args) {
        if (args.length != 1) { access.send(List.of("用法：/genesis factory accept")); return true; }
        UUID invited = connection.player();
        String invitedName = player.getName();
        submit(connection, connection, access, () -> {
            UUID inviter = service.accept(invited);
            notifyOnline(inviter, CommandText.plainLine(invitedName + " 已接受组织邀请。"));
            return List.of("已组成双人模拟组织。集齐另一个双人组织后即可开始四人工厂。");
        });
        return true;
    }

    private void submit(Connection connection, Connection other, PlayerCommandAccess access, Operation operation) {
        UUID owner = connection.player();
        try {
            commands.execute(connection, other, () -> {
                boolean allowed;
                waiting.set(access);
                try { allowed = isCurrent(connection) && isCurrent(other) && access.authorize()
                        && isCurrent(connection) && isCurrent(other); }
                finally { access.cancel(); waiting.compareAndSet(access, null); }
                if (!allowed) {
                    if (isCurrent(connection)) access.respond(List.of("工厂请求已失效，尚未执行；请重新提交原命令。"));
                    return;
                }
                List<String> lines;
                try { lines = operation.run(); }
                catch (IOException failure) {
                    plugin.getLogger().log(Level.SEVERE, "Factory persistence failed for " + owner, failure);
                    lines = List.of("工厂操作未完成，存档未能读写；请稍后重试。");
                } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
                    lines = List.of(CommandText.plainLine("工厂操作未完成：" + failure.getMessage()));
                } catch (RuntimeException failure) {
                    plugin.getLogger().log(Level.WARNING, "Factory operation failed for " + owner, failure);
                    lines = List.of("工厂操作未完成；请联系管理员检查日志。");
                }
                access.respond(lines);
            });
        } catch (RejectedExecutionException full) {
            access.respond(List.of("工厂命令队列已满或玩家连接已失效，请稍后重试。"));
        }
    }

    /** Global snapshots only contain immutable IDs; permissions are always read on the owning entity region. */
    private Map<UUID, Connection> onlineConnections() {
        return plugin.getServer().getOnlinePlayers().stream().map(Player::getUniqueId)
                .map(commands::connection).filter(this::isCurrent)
                .collect(Collectors.toUnmodifiableMap(Connection::player, connection -> connection));
    }

    private void scheduleGlobal(Connection connection, PlayerCommandAccess access, Runnable operation) {
        var invoked = new AtomicBoolean();
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (!invoked.compareAndSet(false, true) || !isCurrent(connection)) return;
                try { if (plugin.isEnabled()) operation.run(); }
                catch (RuntimeException | LinkageError unavailable) { access.respond(List.of("工厂请求未能调度，请稍后重试。")); }
            });
        } catch (RuntimeException | LinkageError unavailable) { access.respond(List.of("工厂请求未能调度，请稍后重试。")); }
    }

    private void broadcastMatch(FactoryReplay replay) {
        if (closed.get()) return;
        var recipients = replay.participants().stream().map(commands::connection).filter(this::isCurrent).toList();
        var invoked = new AtomicBoolean();
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            if (!invoked.compareAndSet(false, true) || closed.get()) return;
            for (Connection recipient : recipients) {
                if (!isCurrent(recipient)) continue;
                Player player = plugin.getServer().getPlayer(recipient.player());
                if (player != null) send(recipient, player, List.of("四人工厂已开始 · match=" + replay.matchId()));
            }
        });
    }

    private void send(Connection connection, Player player, List<String> lines) {
        if (player == null || !isCurrent(connection)) return;
        var delivered = new AtomicBoolean();
        var retired = new AtomicBoolean();
        try {
            var scheduled = player.getScheduler().run(plugin, task -> {
                if (!delivered.compareAndSet(false, true) || retired.get()) return;
                var access = PlayerCommandAccess.capture(plugin, player, connection,
                        current -> !retired.get() && isCurrent(current), List.of(PERMISSION));
                if (access != null) access.send(lines);
            }, () -> retired.set(true));
            if (scheduled == null) retired.set(true);
            else if (retired.get() || !isCurrent(connection)) scheduled.cancel();
        } catch (RuntimeException | LinkageError failure) { retired.set(true); }
    }

    private void notifyOnline(UUID owner, String message) {
        Connection connection = commands.connection(owner);
        if (!isCurrent(connection)) return;
        var invoked = new AtomicBoolean();
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (!invoked.compareAndSet(false, true) || !isCurrent(connection)) return;
                Player player = plugin.getServer().getPlayer(owner);
                if (player != null) send(connection, player, List.of(message));
            });
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.FINE, "Factory notification could not reach player " + owner, failure);
        }
    }

    @Override public void close() {
        closed.set(true);
        var access = waiting.get(); if (access != null) access.cancel();
        commands.close();
        worker.shutdown(plugin.getLogger(), "Factory");
    }

    public boolean isStopped() { return worker.isStopped(); }

    @FunctionalInterface private interface Operation { List<String> run() throws IOException; }
}
