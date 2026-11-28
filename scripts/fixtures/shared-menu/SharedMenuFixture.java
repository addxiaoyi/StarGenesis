package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Console-only diagnostic scheduler gate for isolated test servers. Never deploy to a live server. */
public final class SharedMenuFixture extends JavaPlugin {
    private final Map<String, Runnable> held = new LinkedHashMap<>();
    private final Map<UUID, PermissionAttachment> permissions = new ConcurrentHashMap<>();
    private Object service;
    private Field schedulerField;
    private Consumer<Runnable> original;
    private String armed;
    private int pass;
    private int captured;
    private int released;
    private int scheduled;

    @Override @SuppressWarnings("unchecked") public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            service = field(genesis, "sharedEcology").get(genesis);
            schedulerField = field(service, "scheduler");
            original = (Consumer<Runnable>) schedulerField.get(service);
            schedulerField.set(service, (Consumer<Runnable>) this::schedule);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot install diagnostic scheduler", failure);
        }
    }

    private void schedule(Runnable work) {
        synchronized (this) {
            scheduled++;
            if (armed != null) {
                if (pass == 0) {
                    held.put(armed, work);
                    captured++;
                    getLogger().info("SGSHAREDMENU HELD " + armed);
                    armed = null;
                    return;
                }
                pass--;
            }
        }
        original.accept(work);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        try {
            if (args.length == 3 && args[0].equals("arm")) {
                if (!args[1].matches("[a-z0-9-]{1,48}")) throw new IllegalArgumentException("Invalid label");
                int skip = Integer.parseInt(args[2]);
                synchronized (this) {
                    if (armed != null || held.containsKey(args[1]) || held.size() >= 4 || skip < 0 || skip > 1)
                        throw new IllegalStateException("Diagnostic gate must be idle and bounded");
                    armed = args[1];
                    pass = skip;
                }
                sender.sendMessage("SGSHAREDMENU ARMED " + args[1]);
            } else if (args.length == 2 && args[0].equals("release")) {
                Runnable work;
                synchronized (this) {
                    work = held.remove(args[1]);
                    if (work == null) throw new IllegalStateException("No held work");
                    released++;
                }
                original.accept(() -> {
                    work.run();
                    sender.sendMessage("SGSHAREDMENU FINISHED " + args[1]);
                });
                sender.sendMessage("SGSHAREDMENU RELEASED " + args[1]);
            } else if (args.length == 1 && args[0].equals("count")) {
                synchronized (this) { sender.sendMessage("SGSHAREDMENU COUNT " + scheduled); }
            } else if (args.length == 1 && args[0].equals("drained")) {
                synchronized (this) {
                    if (armed != null || !held.isEmpty() || captured != released)
                        throw new IllegalStateException("Diagnostic work remains pending");
                    sender.sendMessage("SGSHAREDMENU DRAINED captured=" + captured + " released=" + released);
                }
            } else if (args.length == 3 && (args[0].equals("view") || args[0].equals("permission"))) {
                UUID id = UUID.fromString(args[1]);
                var player = getServer().getPlayer(id);
                if (player == null) throw new IllegalArgumentException("Player must be online");
                if (args[0].equals("permission") && !args[2].equals("true") && !args[2].equals("false"))
                    throw new IllegalArgumentException("Permission must be true or false");
                player.getScheduler().run(this, task -> {
                    try {
                        if (args[0].equals("view")) {
                            var holder = player.getOpenInventory().getTopInventory().getHolder();
                            boolean shared = holder != null && holder.getClass().getSimpleName().equals("SharedHolder");
                            boolean busy = shared && field(holder, "busy").getBoolean(holder);
                            sender.sendMessage("SGSHAREDMENU VIEW " + args[2] + " shared=" + shared
                                    + " busy=" + busy + " holder=" + System.identityHashCode(holder));
                        } else {
                            var attachment = permissions.computeIfAbsent(id, ignored -> player.addAttachment(this));
                            attachment.setPermission("stargenesis.ecosystem", Boolean.parseBoolean(args[2]));
                            sender.sendMessage("SGSHAREDMENU PERMISSION " + id + "=" + player.hasPermission("stargenesis.ecosystem"));
                        }
                    } catch (ReflectiveOperationException failure) {
                        getLogger().log(java.util.logging.Level.SEVERE, "SGSHAREDMENU ERROR", failure);
                    }
                }, () -> sender.sendMessage("SGSHAREDMENU ERROR retired player"));
            } else return false;
        } catch (RuntimeException failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "SGSHAREDMENU ERROR", failure);
        }
        return true;
    }

    @Override public void onDisable() {
        if (schedulerField == null || original == null) return;
        try {
            schedulerField.set(service, original);
            synchronized (this) {
                if (armed != null || !held.isEmpty()) getLogger().warning("SGSHAREDMENU ERROR stopped with pending diagnostics");
            }
        } catch (ReflectiveOperationException failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "Cannot restore diagnostic scheduler", failure);
        }
    }

    private static Field field(Object object, String name) throws NoSuchFieldException {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
