package dev.stargenesis.paper.runtime;

import org.bukkit.entity.Player;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A command recipient only; any world, inventory or server access fails the test. */
public final class EditorCommandPlayer {
    public final UUID id;
    public final Player player;
    public final List<String> messages = new ArrayList<>();
    public boolean allowed = true;

    public EditorCommandPlayer(long identity, String permission) {
        id = new UUID(0, identity);
        player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "hasPermission" -> {
                        if (!permission.equals(args[0])) throw new AssertionError("Unexpected permission: " + args[0]);
                        yield allowed;
                    }
                    case "sendMessage" -> {
                        if (args.length != 1 || !(args[0] instanceof String line)) throw new AssertionError("Unexpected message overload");
                        messages.add(line); yield null;
                    }
                    case "toString" -> "EditorCommandPlayer:" + id;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new AssertionError("Unexpected player API: " + method.getName());
                });
    }

    public String text() { return String.join("\n", messages); }
    public void clear() { messages.clear(); }
}
