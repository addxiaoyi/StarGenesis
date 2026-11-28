package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;

/** Trusted console-only diagnostics for disposable servers. Never ship in the production JAR. */
public final class ArenaWorkerFixture extends JavaPlugin {
    private Object service, gate;
    private Method arm;

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            service = field(genesis, "arenaMatches");
            Object store = field(service, "store");
            byte[] bytes;
            try (var input = getResource("gate/ArenaStorageGate.bin")) {
                if (input == null) throw new IllegalStateException("Missing storage gate bytecode");
                bytes = input.readAllBytes();
            }
            Class<?> type = MethodHandles.privateLookupIn(store.getClass(), MethodHandles.lookup()).defineClass(bytes);
            Consumer<String> report = message -> getLogger().info("SGARENAWORKER " + message);
            gate = type.getConstructor(Consumer.class).newInstance(report);
            Field operations = store.getClass().getDeclaredField("operations");
            operations.setAccessible(true);
            operations.set(store, gate);
            arm = type.getMethod("arm", String.class, long.class);
        } catch (Exception failure) { throw new IllegalStateException("Cannot install bounded storage diagnostic", failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        try {
            if (args.length == 3 && args[0].equals("arm")) {
                arm.invoke(gate, args[1], Long.parseLong(args[2]));
                sender.sendMessage("SGARENAWORKER ARMED " + args[1]);
            } else if (args.length == 2 && args[0].equals("heartbeat")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> sender.sendMessage(
                        "SGARENAWORKER HEARTBEAT " + args[1] + " global=" + org.bukkit.Bukkit.isGlobalTickThread()));
            } else if (args.length == 5 && args[0].equals("join")) {
                getServer().getGlobalRegionScheduler().execute(this,
                        () -> join(args[1], args[2], args[3], args[4]));
            } else if (args.length == 7 && args[0].equals("pair")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> {
                    join(args[1] + "-first", args[2], args[3], args[4]);
                    join(args[1] + "-second", args[2], args[5], args[6]);
                });
            } else return false;
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGARENAWORKER ERROR", failure); }
        return true;
    }

    private void join(String label, String room, String actor, String slot) {
        try {
            Method join = service.getClass().getDeclaredMethod("join", UUID.class, UUID.class, String.class, Consumer.class);
            join.setAccessible(true);
            join.invoke(service, UUID.fromString(room), UUID.fromString(actor), slot,
                    (Consumer<String>) response -> getLogger().info("SGARENAWORKER REPLY " + label
                            + " global=" + org.bukkit.Bukkit.isGlobalTickThread() + " | " + response));
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGARENAWORKER ERROR", failure); }
    }

    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }
}
