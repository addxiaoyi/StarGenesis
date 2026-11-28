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
public final class SharedWorkerFixture extends JavaPlugin {
    private Object service, gate;
    private Method arm;

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            service = field(genesis, "sharedEcology");
            Object store = field(field(service, "commands"), "store");
            byte[] bytes;
            try (var input = getResource("gate/EcologyStorageGate.bin")) {
                if (input == null) throw new IllegalStateException("Missing storage gate bytecode");
                bytes = input.readAllBytes();
            }
            Class<?> type = MethodHandles.privateLookupIn(store.getClass(), MethodHandles.lookup()).defineClass(bytes);
            Consumer<String> report = message -> getLogger().info("SGSHAREDWORKER " + message);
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
                sender.sendMessage("SGSHAREDWORKER ARMED " + args[1]);
            } else if (args.length == 2 && args[0].equals("heartbeat")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> sender.sendMessage(
                        "SGSHAREDWORKER HEARTBEAT " + args[1] + " global=" + org.bukkit.Bukkit.isGlobalTickThread()));
            } else if (args.length == 5 && args[0].equals("step")) {
                getServer().getGlobalRegionScheduler().execute(this,
                        () -> execute(args[1], args[2], new String[] {"step", args[3], args[4]}));
            } else if (args.length == 6 && args[0].equals("pair")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> {
                    execute(args[1] + "-first", args[2], new String[] {"step", args[3], args[4]});
                    execute(args[1] + "-second", args[2], new String[] {"remove", args[3], args[5]});
                });
            } else if (args.length == 2 && args[0].equals("available")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> {
                    try {
                        Method available = service.getClass().getDeclaredMethod("requireAvailable");
                        available.setAccessible(true); available.invoke(service);
                        sender.sendMessage("SGSHAREDWORKER AVAILABLE " + args[1]
                                + " global=" + org.bukkit.Bukkit.isGlobalTickThread());
                    } catch (Exception failure) { throw new IllegalStateException(failure); }
                });
            } else return false;
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGSHAREDWORKER ERROR", failure); }
        return true;
    }

    private void execute(String label, String actor, String[] arguments) {
        try {
            Method execute = service.getClass().getDeclaredMethod("execute", UUID.class, String[].class, Consumer.class);
            execute.setAccessible(true);
            execute.invoke(service, UUID.fromString(actor), arguments,
                    (Consumer<String>) response -> getLogger().info("SGSHAREDWORKER REPLY " + label
                            + " global=" + org.bukkit.Bukkit.isGlobalTickThread() + " | " + response));
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGSHAREDWORKER ERROR", failure); }
    }

    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }
}
