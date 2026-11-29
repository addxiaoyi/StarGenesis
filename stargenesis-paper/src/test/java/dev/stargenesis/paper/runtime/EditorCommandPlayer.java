package dev.stargenesis.paper.runtime;

import org.bukkit.entity.Player;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Strict synchronous entity-region fixture; world, scheduler and inventory operations are forbidden. */
public final class EditorCommandPlayer {
    public final UUID id;
    public Player player;
    public final List<String> messages = new ArrayList<>();
    public boolean allowed = true, online = true, failSend, failPermission;
    public int sendFailures;
    public Runnable onSend = () -> { }, onPermission = () -> { };
    private final Environment environment;
    private final String permission;

    private EditorCommandPlayer(Environment environment, long identity, String permission) {
        this.environment = environment; this.permission = permission;
        id = new UUID(0, identity);
        player = newPlayer();
    }

    public Player newPlayer() {
        return proxy(Player.class, (method, args) -> {
            if (method.equals("getUniqueId")) return id;
            assertSame(environment.thread, Thread.currentThread());
            assertEquals(id, environment.regionOwner, "Player API must run on owning region: " + method);
            return switch (method) {
                    case "getServer" -> environment.server;
                    case "isOnline" -> online;
                    case "hasPermission" -> {
                        if (failPermission) throw new IllegalStateException("private permission failure");
                        if (!permission.equals(args[0])) throw new AssertionError("Unexpected permission: " + args[0]);
                        boolean granted = allowed; onPermission.run(); yield granted;
                    }
                    case "sendMessage" -> {
                        if (failSend || sendFailures-- > 0) throw new IllegalStateException("private send failure");
                        if (args.length != 1 || !(args[0] instanceof String line)) throw new AssertionError("Unexpected message overload");
                        messages.add(line); onSend.run(); yield null;
                    }
                    default -> throw new AssertionError("Unexpected player API: " + method);
                };
        });
    }

    public String text() { return String.join("\n", messages); }
    public void clear() { messages.clear(); }

    public static void assertPlain(List<String> lines) {
        assertFalse(lines.isEmpty());
        for (String line : lines) {
            assertTrue(line.codePointCount(0, line.length()) <= 512, "Response exceeds 512 code points");
            assertFalse(line.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '§'
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR));
        }
    }

    public static final class Environment {
        private final Thread thread = Thread.currentThread();
        private UUID regionOwner;
        private final List<EditorCommandPlayer> players = new ArrayList<>();
        public final List<LogRecord> logs = new ArrayList<>();
        public boolean enabled = true, sameServer = true;
        public final Server server;
        public final Plugin plugin;

        public Environment() {
            Logger logger = Logger.getAnonymousLogger(); logger.setUseParentHandlers(false);
            logger.addHandler(new Handler() {
                public void publish(LogRecord record) { logs.add(record); }
                public void flush() { }
                public void close() { }
            });
            server = proxy(Server.class, (method, args) -> switch (method) {
                case "isOwnedByCurrentRegion" -> Thread.currentThread() == thread && players.stream()
                        .anyMatch(p -> p.id.equals(regionOwner) && p.player == args[0]);
                case "getPlayer" -> players.stream().filter(p -> p.online && p.id.equals(args[0]))
                        .map(p -> p.player).findFirst().orElse(null);
                default -> throw new AssertionError(method);
            });
            plugin = proxy(Plugin.class, (method, args) -> switch (method) {
                case "isEnabled" -> enabled;
                case "getServer" -> sameServer ? server : null;
                case "getLogger" -> logger;
                default -> throw new AssertionError(method);
            });
        }

        public EditorCommandPlayer player(long identity, String permission) {
            var actor = new EditorCommandPlayer(this, identity, permission); players.add(actor); return actor;
        }

        public boolean onRegion(EditorCommandPlayer actor, BooleanSupplier action) {
            assertSame(thread, Thread.currentThread()); UUID previous = regionOwner; regionOwner = actor.id;
            try { return action.getAsBoolean(); } finally { regionOwner = previous; }
        }
    }

    private interface Call { Object invoke(String method, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked") private static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "toString" -> type.getSimpleName() + " proxy";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new AssertionError(method);
            };
            return call.invoke(method.getName(), args == null ? new Object[0] : args);
        });
    }
}
