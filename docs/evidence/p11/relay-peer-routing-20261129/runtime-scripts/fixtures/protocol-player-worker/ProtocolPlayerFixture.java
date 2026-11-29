package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.UUID;

/** Console-only bounded delays for disposable servers; filesystem operations still use the production store. */
public final class ProtocolPlayerFixture extends JavaPlugin {
    private Object menu;
    private Delay delay;
    private record Delay(String label, long millis, String stage, UUID owner, String domain, Player player) { }

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            menu = field(genesis, "protocolMenu");
            Object state;
            try { state = field(field(genesis, "protocolPlayers"), "chips"); }
            catch (NoSuchFieldException baseline) { state = field(menu, "stateStore"); }
            Object files = field(state, "files");
            wrap(files, "replacer", "write");
            wrap(files, "directoryForcer", "read");
        } catch (Exception failure) { throw new IllegalStateException("Cannot install protocol player diagnostic", failure); }
    }

    private void wrap(Object files, String name, String stage) throws ReflectiveOperationException {
        Field field = files.getClass().getDeclaredField(name); field.setAccessible(true);
        Object delegate = field.get(files);
        field.set(files, Proxy.newProxyInstance(files.getClass().getClassLoader(), new Class<?>[] {field.getType()}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return method.invoke(delegate, args);
            Path path = (Path) args[stage.equals("write") ? 1 : 0];
            delay(stage, path);
            try { method.setAccessible(true); return method.invoke(delegate, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }));
    }

    private void delay(String stage, Path path) throws InterruptedException {
        Delay active;
        synchronized (this) {
            if (delay == null || !delay.stage.equals(stage)) return;
            boolean matches = stage.equals("read") ? path.getFileName().toString().equals(delay.owner.toString())
                    : path.getFileName().toString().equals(delay.domain + ".state")
                    && path.getParent().getFileName().toString().equals(delay.owner.toString());
            if (!matches) return;
            active = delay; delay = null;
        }
        getLogger().info("SGPLAYERWORKER HELD " + active.label + " global=" + org.bukkit.Bukkit.isGlobalTickThread()
                + " thread=" + Thread.currentThread().getName() + " delay_ms=" + active.millis);
        getServer().getGlobalRegionScheduler().execute(this, () -> getLogger().info("SGPLAYERWORKER HEARTBEAT " + active.label));
        if (active.player != null) active.player.getScheduler().execute(this,
                () -> getLogger().info("SGPLAYERWORKER ENTITY " + active.label + " owned=" + org.bukkit.Bukkit.isOwnedByCurrentRegion(active.player)), () -> { }, 1L);
        Thread.sleep(active.millis);
        getLogger().info("SGPLAYERWORKER RELEASED " + active.label);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (args.length == 6 && args[0].equals("arm")) {
            long millis = Long.parseLong(args[2]);
            if (!args[1].matches("[a-z0-9-]{1,32}") || millis < 1 || millis > 35_000
                    || !java.util.Set.of("read", "write").contains(args[3])
                    || !java.util.Set.of("protocol-chips", "protocol-inbox").contains(args[5])) return false;
            UUID owner = UUID.fromString(args[4]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                synchronized (this) {
                    if (delay != null) throw new IllegalStateException("Delay already armed");
                    delay = new Delay(args[1], millis, args[3], owner, args[5], getServer().getPlayer(owner));
                }
                getLogger().info("SGPLAYERWORKER ARMED " + args[1]);
            });
        } else if (args.length == 3 && args[0].equals("permission")
                && java.util.Set.of("true", "false").contains(args[2])) {
            UUID owner = UUID.fromString(args[1]);
            boolean allowed = Boolean.parseBoolean(args[2]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                Player player = getServer().getPlayer(owner);
                if (player == null) throw new IllegalStateException("Player is offline");
                player.getScheduler().execute(this, () -> {
                    player.addAttachment(this, "stargenesis.protocol", allowed);
                    getLogger().info("SGPLAYERWORKER PERMISSION " + owner + "=" + allowed);
                }, () -> { }, 1L);
            });
        } else if (args.length == 2 && args[0].equals("pair")) {
            UUID id = UUID.fromString(args[1]);
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                Player player = getServer().getPlayer(id);
                if (player == null) throw new IllegalStateException("Player is offline");
                player.getScheduler().execute(this, () -> {
                    invoke(player, new String[] {"protocol", "reset"});
                    invoke(player, new String[] {"protocol", "inbox", "clear"});
                }, () -> { }, 1L);
            });
        } else return false;
        return true;
    }

    private void invoke(Player player, String[] arguments) {
        try {
            var method = menu.getClass().getDeclaredMethod("execute", Player.class, String[].class);
            method.setAccessible(true); method.invoke(menu, player, arguments);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }
    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(value);
    }
}
