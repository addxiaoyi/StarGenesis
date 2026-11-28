package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Consumer;

/** Trusted console-only diagnostics for disposable servers. Never ship in the production JAR. */
public final class FactoryWorkerFixture extends JavaPlugin {
    private Object service, relay, gate;
    private Method arm;

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            service = field(genesis, "factoryService");
            relay = field(genesis, "factoryCommandRelay");
            Object storage = field(service, "storage");
            byte[] bytes;
            try (var input = getResource("gate/FactoryStorageGate.bin")) {
                if (input == null) throw new IllegalStateException("Missing storage gate bytecode");
                bytes = input.readAllBytes();
            }
            Class<?> type = MethodHandles.privateLookupIn(storage.getClass(), MethodHandles.lookup()).defineClass(bytes);
            Consumer<String> report = message -> getLogger().info("SGFACTORYWORKER " + message);
            gate = type.getConstructor(Consumer.class).newInstance(report);
            Field operations = storage.getClass().getDeclaredField("operations");
            operations.setAccessible(true); operations.set(storage, gate);
            arm = type.getMethod("arm", String.class, long.class, String.class);
        } catch (Exception failure) { throw new IllegalStateException("Cannot install bounded storage diagnostic", failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        try {
            if (args.length == 4 && args[0].equals("arm")) {
                arm.invoke(gate, args[1], Long.parseLong(args[2]), args[3]);
                sender.sendMessage("SGFACTORYWORKER ARMED " + args[1]);
            } else if (args.length == 2 && args[0].equals("heartbeat")) {
                getServer().getGlobalRegionScheduler().execute(this, () -> sender.sendMessage(
                        "SGFACTORYWORKER HEARTBEAT " + args[1] + " global=" + org.bukkit.Bukkit.isGlobalTickThread()));
            } else if (args.length >= 4 && args.length <= 12 && args[0].equals("execute")) {
                getServer().getGlobalRegionScheduler().execute(this,
                        () -> execute(args[1], args[2], Arrays.copyOfRange(args, 3, args.length)));
            } else if (args.length == 4 && args[0].equals("pair")) {
                long tick = Long.parseLong(args[3]);
                getServer().getGlobalRegionScheduler().execute(this, () -> {
                    execute(args[1] + "-first", args[2], new String[] {"advance", Long.toString(tick), "1"});
                    execute(args[1] + "-second", args[2], new String[] {"advance", Long.toString(tick + 1), "1"});
                });
            } else if (args.length == 3 && args[0].equals("receive") && args[2].length() < 11_000) {
                byte[] packet = Base64.getDecoder().decode(args[2]);
                getServer().getGlobalRegionScheduler().execute(this, () -> {
                    try {
                        Method receive = relay.getClass().getDeclaredMethod("receive", byte[].class);
                        receive.setAccessible(true); receive.invoke(relay, (Object) packet);
                        sender.sendMessage("SGFACTORYWORKER RECEIVED " + args[1]
                                + " global=" + org.bukkit.Bukkit.isGlobalTickThread());
                    } catch (Exception failure) { throw new IllegalStateException(failure); }
                });
            } else return false;
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGFACTORYWORKER ERROR", failure); }
        return true;
    }

    private void execute(String label, String actor, String[] arguments) {
        try {
            Method execute = service.getClass().getDeclaredMethod("execute", UUID.class, String[].class, Consumer.class);
            execute.setAccessible(true);
            execute.invoke(service, UUID.fromString(actor), arguments,
                    (Consumer<String>) response -> getLogger().info("SGFACTORYWORKER REPLY " + label
                            + " global=" + org.bukkit.Bukkit.isGlobalTickThread() + " | " + response));
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGFACTORYWORKER ERROR", failure); }
    }

    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(value);
    }
}
