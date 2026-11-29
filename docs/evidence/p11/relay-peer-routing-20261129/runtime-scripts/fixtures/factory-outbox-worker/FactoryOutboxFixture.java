package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Consumer;

/** Console-only diagnostics installed only in disposable runtime tests. */
public final class FactoryOutboxFixture extends JavaPlugin {
    private Object relay, gate;
    private Method arm;

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            relay = field(genesis, "factoryCommandRelay");
            Object storage = field(field(relay, "outbox"), "storagePaths");
            byte[] bytes;
            try (var input = getResource("gate/FactoryOutboxGate.bin")) {
                if (input == null) throw new IllegalStateException("Missing outbox gate bytecode");
                bytes = input.readAllBytes();
            }
            Class<?> type = MethodHandles.privateLookupIn(storage.getClass(), MethodHandles.lookup()).defineClass(bytes);
            Consumer<String> report = message -> {
                getLogger().info("SGFACTORYOUTBOX " + message);
                if (message.startsWith("HELD ")) {
                    String label = message.split(" ")[1];
                    getServer().getGlobalRegionScheduler().execute(this, () -> getLogger().info(
                            "SGFACTORYOUTBOX HEARTBEAT " + label + " global=" + org.bukkit.Bukkit.isGlobalTickThread()));
                }
            };
            gate = type.getConstructor(Consumer.class).newInstance(report);
            Field operations = storage.getClass().getDeclaredField("operations");
            operations.setAccessible(true); operations.set(storage, gate);
            arm = type.getMethod("arm", String.class, long.class, String.class);
        } catch (Exception failure) { throw new IllegalStateException("Cannot install outbox diagnostic", failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        try {
            if (args.length == 4 && args[0].equals("arm")) {
                arm.invoke(gate, args[1], Long.parseLong(args[2]), args[3]);
                sender.sendMessage("SGFACTORYOUTBOX ARMED " + args[1]);
            } else if (args.length == 1 && args[0].equals("scan")) {
                global(() -> invoke("dispatchPending", new Class<?>[0]));
            } else if (args.length == 3 && args[0].equals("receive") && args[2].length() < 11_000) {
                byte[] packet = Base64.getDecoder().decode(args[2]);
                global(() -> {
                    invoke("receive", new Class<?>[] {byte[].class}, (Object) packet);
                    sender.sendMessage("SGFACTORYOUTBOX RECEIVED " + args[1]);
                });
            } else if (args.length == 3 && (args[0].equals("execute") || args[0].equals("pair"))) {
                global(() -> {
                    execute(args[1] + "-first", args[2]);
                    if (args[0].equals("pair")) execute(args[1] + "-second", args[2]);
                });
            } else return false;
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGFACTORYOUTBOX ERROR", failure); }
        return true;
    }

    private void execute(String label, String actor) {
        invoke("execute", new Class<?>[] {UUID.class, String.class, String[].class, Consumer.class},
                UUID.fromString(actor), "hub_b", new String[] {"status"},
                (Consumer<String>) reply -> getLogger().info("SGFACTORYOUTBOX REPLY " + label
                        + " global=" + org.bukkit.Bukkit.isGlobalTickThread() + " | " + reply));
    }

    private void global(Runnable work) { getServer().getGlobalRegionScheduler().execute(this, work); }
    private void invoke(String name, Class<?>[] types, Object... args) {
        try { Method method = relay.getClass().getDeclaredMethod(name, types); method.setAccessible(true); method.invoke(relay, args); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    private static Object field(Object value, String name) throws ReflectiveOperationException {
        for (Class<?> type = value.getClass(); type != null; type = type.getSuperclass()) {
            try { Field field = type.getDeclaredField(name); field.setAccessible(true); return field.get(value); }
            catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
}
