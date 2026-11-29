package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.UUID;

/** Only holds the entity completion immediately following one real inbox commit. Console-only, 30s limit. */
public final class ProtocolLocalFixture extends JavaPlugin {
    private Object network;
    private volatile Hold hold;
    private static final class Hold {
        final UUID owner;
        boolean renamed, barrierFinished, observedCommit;
        Runnable release;
        Hold(UUID owner) { this.owner = owner; }
    }

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            network = field(genesis, "protocolNetwork");
            Object players = field(genesis, "protocolPlayers"), files = field(field(players, "chips"), "files");
            wrap(files, "directoryForcer", (method, delegate, args) -> {
                Hold active = hold;
                if (active != null) active.barrierFinished = false;
                Object result = call(method, delegate, args);
                if (active != null && active.renamed) {
                    active.renamed = false; active.barrierFinished = true;
                    getLogger().info("SGLOCAL COMMITTED " + active.owner);
                }
                return result;
            });
            wrap(files, "replacer", (method, delegate, args) -> {
                Object result = call(method, delegate, args);
                Path target = (Path) args[1]; Hold active = hold;
                if (active != null && !active.observedCommit && target.getFileName().toString().equals("protocol-inbox.state")
                        && target.getParent().getFileName().toString().equals(active.owner.toString())) { active.renamed = true; active.observedCommit = true; }
                return result;
            });
            wrap(players, "callbacks", (method, delegate, args) -> {
                Hold active = hold;
                if (active != null && active.barrierFinished) {
                    active.barrierFinished = false;
                    synchronized (active) {
                        if (active.release != null) throw new IllegalStateException("Duplicate held callback");
                        active.release = () -> {
                            try {
                                if (!Boolean.TRUE.equals(call(method, delegate, args))) ((Runnable) args[2]).run();
                            } catch (Throwable failure) { throw new IllegalStateException(failure); }
                        };
                    }
                    getLogger().info("SGLOCAL HELD " + active.owner);
                    return true;
                }
                return call(method, delegate, args);
            });
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (args.length == 2 && args[0].equals("arm")) {
            UUID owner = UUID.fromString(args[1]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                if (hold != null) throw new IllegalStateException("Already armed");
                Hold active = new Hold(owner); hold = active;
                getLogger().info("SGLOCAL ARMED " + owner);
                getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
                    if (hold == active) release();
                }, 600);
            });
        } else if (args.length == 1 && args[0].equals("release")) {
            getServer().getGlobalRegionScheduler().execute(this, this::release);
        } else if (args.length == 3 && args[0].equals("status") && args[1].matches("[a-z0-9-]{1,32}")) {
            UUID owner = UUID.fromString(args[2]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                try {
                    Object hub = field(network, "hub");
                    Class<?> type = Class.forName("dev.stargenesis.api.sim.AgentId", true, network.getClass().getClassLoader());
                    Object id = type.getConstructor(UUID.class).newInstance(owner);
                    int count = hub == null || !((java.util.Set<?>) hub.getClass().getMethod("participants").invoke(hub)).contains(id) ? 0 : ((java.util.List<?>) hub.getClass().getMethod("pendingMessages", type).invoke(hub, id)).size();
                    Object tracker = field(network, "flushing");
                    boolean flushing;
                    if (tracker instanceof java.util.Set<?> set) flushing = set.contains(id);
                    else { Method contains = tracker.getClass().getDeclaredMethod("contains", type); contains.setAccessible(true); flushing = (boolean) contains.invoke(tracker, id); }
                    getLogger().info("SGLOCAL STATUS " + args[1] + " pending=" + count + " flushing=" + flushing);
                } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
            });
        } else return false;
        return true;
    }

    private void release() {
        Hold active = hold; hold = null;
        if (active == null) return;
        synchronized (active) { if (active.release != null) active.release.run(); }
        getLogger().info("SGLOCAL RELEASED " + active.owner);
    }
    @Override public void onDisable() { release(); }
    private static Object call(Method method, Object delegate, Object[] args) throws Throwable {
        try { method.setAccessible(true); return method.invoke(delegate, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
    private static void wrap(Object value, String name, Hook hook) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); Object delegate = field.get(value);
        field.set(value, Proxy.newProxyInstance(value.getClass().getClassLoader(), new Class<?>[] {field.getType()},
                (proxy, method, args) -> method.getDeclaringClass() == Object.class ? call(method, delegate, args) : hook.run(method, delegate, args)));
    }
    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(value);
    }
    @FunctionalInterface private interface Hook { Object run(Method method, Object delegate, Object[] args) throws Throwable; }
}
