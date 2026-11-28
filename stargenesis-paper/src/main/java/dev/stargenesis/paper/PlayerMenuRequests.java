package dev.stargenesis.paper;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** One pending menu intent per player across features. Call player-facing methods on its owning thread. */
final class PlayerMenuRequests implements Listener {
    private final ConcurrentHashMap<UUID, Request> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    Request begin(Player player) {
        var request = new Request(player.getUniqueId(), player, player.getOpenInventory().getTopInventory());
        synchronized (pending) {
            if (closed) return null;
            pending.put(request.owner, request);
        }
        return request;
    }

    boolean current(Player player, Request request) {
        return !closed && request != null && request.player == player && pending.get(request.owner) == request
                && player.getOpenInventory().getTopInventory() == request.origin;
    }

    /** Consume only this request, including an invalid origin. An old callback cannot remove a newer intent. */
    boolean take(Player player, Request request) {
        if (request == null || request.player != player) return false;
        boolean current = current(player, request);
        return pending.remove(request.owner, request) && current;
    }

    void cancel(Player player) {
        pending.computeIfPresent(player.getUniqueId(), (id, request) -> request.player == player ? null : request);
    }

    @EventHandler public void onClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player) cancel(player);
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { cancel(event.getPlayer()); }

    void close() {
        synchronized (pending) { closed = true; pending.clear(); }
    }

    static final class Request {
        private final UUID owner;
        private final Player player;
        private final Inventory origin;
        private Request(UUID owner, Player player, Inventory origin) {
            this.owner = owner; this.player = player; this.origin = origin;
        }
    }
}
