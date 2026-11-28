package dev.stargenesis.paper;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolConnectionsTest {
    @Test void oldQuitCannotRemoveNewLoginEvenWhenBukkitPlayersAreEqualByUuid() {
        UUID owner = UUID.randomUUID();
        Player old = player(owner), current = player(owner);
        assertEquals(old, current); assertNotSame(old, current);
        for (Map<UUID, Player> connections : List.<Map<UUID, Player>>of(new HashMap<>(), new ConcurrentHashMap<>())) {
            connections.put(owner, current);
            ProtocolNetworkService.removeConnection(connections, owner, old);
            assertSame(current, connections.get(owner));
            ProtocolNetworkService.removeConnection(connections, owner, current);
            assertTrue(connections.isEmpty());
        }
    }

    private Player player(UUID owner) {
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "equals" -> args[0] instanceof Player other && owner.equals(other.getUniqueId());
                    case "hashCode" -> owner.hashCode();
                    case "toString" -> owner.toString();
                    default -> throw new AssertionError("Unexpected player access");
                });
    }
}
