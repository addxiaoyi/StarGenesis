package dev.stargenesis.paper;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

/** Names are copied on each player's entity region, never read from another region during completion. */
final class GenesisPlayerNames implements Listener, AutoCloseable {
    static final int MAX_NAMES = 1024;
    private record Entry(Player player, String name) { }
    private static final class Capture {
        final Player player;
        ScheduledTask task;
        boolean active = true;
        Capture(Player player) { this.player = player; }
    }
    private final Plugin plugin;
    private final Server server;
    private final Map<UUID, Entry> names = new HashMap<>();
    private final Set<Capture> pending = new HashSet<>();
    private boolean closed, started;

    GenesisPlayerNames(Plugin plugin) { this.plugin = plugin; server = plugin.getServer(); }

    void start() {
        synchronized (names) { if (closed || started) return; started = true; }
        server.getPluginManager().registerEvents(this, plugin);
        // Only capture the entity scheduler here. Names and connection state are read in its callback.
        for (Player player : server.getOnlinePlayers()) {
            var capture = new Capture(player);
            synchronized (names) {
                if (closed) return;
                if (pending.size() >= MAX_NAMES) break;
                pending.add(capture);
            }
            try {
                var task = player.getScheduler().run(plugin, ignored -> complete(capture), () -> retire(capture));
                boolean cancel;
                synchronized (names) {
                    capture.task = task;
                    cancel = closed || !capture.active || task == null;
                    if (cancel) capture.active = false;
                    if (task == null) pending.remove(capture);
                }
                if (cancel && task != null) cancel(capture);
            } catch (RuntimeException | LinkageError unavailable) { retire(capture); }
        }
    }

    private void complete(Capture capture) {
        synchronized (names) {
            if (closed || !capture.active) return;
            capture.active = false; pending.remove(capture);
        }
        capture(capture.player);
    }

    private void retire(Capture capture) {
        synchronized (names) { capture.active = false; pending.remove(capture); }
        remove(capture.player);
    }

    private void cancel(Capture capture) {
        // Keep a failed cancellation handle so repeated close can retry it.
        try {
            capture.task.cancel();
            synchronized (names) { pending.remove(capture); }
        } catch (RuntimeException | LinkageError unavailable) {
            synchronized (names) { pending.add(capture); }
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) { capture(event.getPlayer()); }
    @EventHandler public void onQuit(PlayerQuitEvent event) { remove(event.getPlayer()); }

    private void capture(Player player) {
        synchronized (names) { if (closed) return; }
        try {
            if (!current(player)) return;
            UUID id = player.getUniqueId();
            String name = player.getName();
            if (name == null || !name.matches("[A-Za-z0-9_]{1,16}") || !current(player)) return;
            synchronized (names) {
                if (!closed && (names.containsKey(id) || names.size() < MAX_NAMES)) names.put(id, new Entry(player, name));
            }
        } catch (RuntimeException | LinkageError unavailable) { remove(player); }
    }

    private boolean current(Player player) {
        return plugin.isEnabled() && plugin.getServer() == server && server.isOwnedByCurrentRegion(player)
                && player.getServer() == server && player.isOnline() && server.getPlayer(player.getUniqueId()) == player;
    }

    private void remove(Player player) {
        synchronized (names) { names.entrySet().removeIf(e -> e.getValue().player() == player); }
    }

    List<String> snapshot(Player viewer) {
        try {
            synchronized (names) { if (closed) return List.of(); }
            if (!current(viewer)) return List.of();
            List<Map.Entry<UUID, Entry>> copied;
            synchronized (names) { copied = names.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue())).toList(); }
            var result = copied.stream().filter(e -> server.getPlayer(e.getKey()) == e.getValue().player())
                    .filter(e -> viewer.canSee(e.getValue().player())).map(e -> e.getValue().name()).sorted().toList();
            if (!current(viewer)) return List.of();
            synchronized (names) { return closed ? List.of() : result; }
        } catch (RuntimeException | LinkageError unavailable) { return List.of(); }
    }

    @Override public void close() {
        List<Capture> captures;
        synchronized (names) {
            closed = true; names.clear(); captures = List.copyOf(pending);
            captures.forEach(c -> c.active = false);
        }
        for (Capture capture : captures) if (capture.task != null) cancel(capture);
        HandlerList.unregisterAll(this);
        synchronized (names) {
            if (!pending.isEmpty()) throw new IllegalStateException("Player-name task cancellation incomplete");
        }
    }
}
