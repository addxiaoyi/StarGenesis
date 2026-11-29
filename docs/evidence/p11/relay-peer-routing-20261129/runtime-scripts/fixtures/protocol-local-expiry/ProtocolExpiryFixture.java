package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Console-only controlled inbox barriers and logical-clock advancement on disposable servers. */
public final class ProtocolExpiryFixture extends JavaPlugin {
    private Object network;
    private volatile Hold hold;
    private static final class Hold {
        final String label, stage;
        final UUID owner;
        final CountDownLatch release = new CountDownLatch(1);
        boolean claimed;
        Hold(String label, String stage, UUID owner) { this.label = label; this.stage = stage; this.owner = owner; }
    }
    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            network = field(genesis, "protocolNetwork");
            Object files = field(field(field(genesis, "protocolPlayers"), "chips"), "files");
            wrap(files, "directoryForcer", (method, delegate, args) -> {
                Path directory = (Path) args[0]; Hold active = hold;
                if (active != null && active.stage.equals("read") && directory.getFileName().toString().equals(active.owner.toString())
                        && java.util.Arrays.stream(Thread.currentThread().getStackTrace()).anyMatch(frame -> frame.getClassName().equals("dev.stargenesis.paper.ProtocolInboxStore"))) pause(active);
                return call(method, delegate, args);
            });
            wrap(files, "replacer", (method, delegate, args) -> {
                Path target = (Path) args[1]; Hold active = hold;
                boolean matches = active != null && target.getFileName().toString().equals("protocol-inbox.state")
                        && target.getParent().getFileName().toString().equals(active.owner.toString());
                if (matches && active.stage.equals("write")) pause(active);
                Object result = call(method, delegate, args);
                if (matches && active.stage.equals("uncertain") && pause(active)) throw new IOException("Injected uncertain inbox rename");
                return result;
            });
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    private boolean pause(Hold active) throws InterruptedException {
        synchronized (active) { if (active.claimed) return false; active.claimed = true; }
        getLogger().info("SGEXPIRY HELD " + active.label + " stage=" + active.stage + " global=" + org.bukkit.Bukkit.isGlobalTickThread()
                + " thread=" + Thread.currentThread().getName());
        if (!active.release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Diagnostic barrier timed out");
        getLogger().info("SGEXPIRY RELEASED " + active.label); return true;
    }
    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (args.length == 4 && args[0].equals("arm") && args[1].matches("[a-z-]{1,32}")
                && java.util.Set.of("read", "write", "uncertain").contains(args[2])) {
            Hold active = new Hold(args[1], args[2], UUID.fromString(args[3]));
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                if (hold != null) throw new IllegalStateException("Already armed");
                hold = active; getLogger().info("SGEXPIRY ARMED " + active.label);
            });
        } else if (args.length == 2 && args[0].equals("release")) {
            Hold active = hold;
            if (active == null || !active.label.equals(args[1])) return false;
            hold = null; active.release.countDown();
        } else if (args.length == 3 && java.util.Set.of("expire", "status").contains(args[0]) && args[1].matches("[a-z-]{1,32}")) {
            UUID owner = UUID.fromString(args[2]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                try {
                    Object hub = field(network, "hub");
                    Class<?> agentType = Class.forName("dev.stargenesis.api.sim.AgentId", true, network.getClass().getClassLoader());
                    Object id = agentType.getConstructor(UUID.class).newInstance(owner);
                    Method pending = hub.getClass().getMethod("pendingMessages", agentType), tick = hub.getClass().getMethod("tick");
                    if (args[0].equals("expire")) {
                        List<?> messages = (List<?>) pending.invoke(hub, id);
                        if (messages.isEmpty()) throw new IllegalStateException("No pending message");
                        long expiry = Long.MAX_VALUE;
                        for (Object message : messages) expiry = Math.min(expiry, (long) message.getClass().getMethod("expiresAt").invoke(message));
                        long before = (long) tick.invoke(hub);
                        if (expiry - before < 1 || expiry - before > 1200) throw new IllegalStateException("Unexpected remaining lifetime");
                        Method advance = network.getClass().getDeclaredMethod("tick"); advance.setAccessible(true);
                        while ((long) tick.invoke(hub) < expiry) advance.invoke(network);
                        getLogger().info("SGEXPIRY ADVANCED " + args[1] + " from=" + before + " to=" + tick.invoke(hub));
                    }
                    Object flushing = field(network, "flushing");
                    boolean active = flushing instanceof java.util.Map<?, ?> map ? map.containsKey(id) : flushing instanceof java.util.Set<?> set ? set.contains(id) : contains(flushing, agentType, id);
                    getLogger().info("SGEXPIRY STATUS " + args[1] + " pending=" + (((java.util.Set<?>) hub.getClass().getMethod("participants").invoke(hub)).contains(id) ? ((List<?>) pending.invoke(hub, id)).size() : 0) + " flushing=" + active);
                } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
            });
        } else return false;
        return true;
    }
    @Override public void onDisable() { Hold active = hold; if (active != null) active.release.countDown(); }
    private static boolean contains(Object tracker, Class<?> agentType, Object id) throws ReflectiveOperationException {
        Method method = tracker.getClass().getDeclaredMethod("contains", agentType); method.setAccessible(true); return (boolean) method.invoke(tracker, id);
    }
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
