package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Console-only queue gates in disposable servers. Normal production commands and storage remain intact. */
public final class MenuRequestFixture extends JavaPlugin {
    private final Map<String, ThreadPoolExecutor> workers = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
    private final Map<UUID, org.bukkit.permissions.PermissionAttachment> permissions = new ConcurrentHashMap<>();

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            for (var entry : Map.of("program", "programEditor", "blueprint", "blueprintEditor", "laboratory", "laboratory",
                    "ecology", "ecosystemMenu", "arena", "arenaRulesetMenu").entrySet())
                workers.put(entry.getKey(), (ThreadPoolExecutor) field(field(field(field(genesis, entry.getValue()), "store"), "worker"), "worker"));
            workers.put("protocol", (ThreadPoolExecutor) field(field(field(genesis, "protocolPlayers"), "worker"), "worker"));
            workers.put("shared", (ThreadPoolExecutor) field(field(genesis, "sharedEcology"), "worker"));
            workers.put("factory", (ThreadPoolExecutor) field(field(genesis, "factoryService"), "worker"));
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) || args.length < 2 || !args[1].matches("[a-z0-9-]{1,50}")) return false;
        String label = args[1];
        try {
            if (args[0].equals("hold") && args.length == 3) {
                CountDownLatch gate = new CountDownLatch(1);
                if (gates.putIfAbsent(label, gate) != null) throw new IllegalStateException("Gate exists");
                worker(args[2]).execute(() -> {
                    report("HELD " + label + " thread=" + Thread.currentThread().getName());
                    try {
                        if (!gate.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Gate timed out: " + label);
                        report("RELEASED " + label);
                    } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
                    finally { gates.remove(label, gate); }
                });
            } else if (args[0].equals("release") && args.length == 2) {
                var gate = gates.get(label); if (gate == null) throw new IllegalStateException("Missing gate"); gate.countDown();
            } else if (args[0].equals("dispatch") && args.length >= 4 && args.length <= 16) {
                onPlayer(UUID.fromString(args[2]), player -> {
                    player.performCommand("genesis " + String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
                    report("DISPATCHED " + label);
                });
            } else if (args[0].equals("fence") && args.length == 4) {
                UUID owner = UUID.fromString(args[2]);
                worker(args[3]).execute(() -> getServer().getGlobalRegionScheduler().execute(this, () -> {
                    Player player = getServer().getPlayer(owner);
                    if (player == null) throw new IllegalStateException("Player offline");
                    player.getScheduler().execute(this, () -> snapshot(label, player), () -> report("RETIRED " + label), 4L);
                }));
            } else if (args[0].equals("close") && args.length == 3) {
                onPlayer(UUID.fromString(args[2]), player -> { player.closeInventory(); report("CLOSED " + label); });
            } else if (args[0].equals("permission") && args.length == 5) {
                String feature = args[3];
                if (!java.util.Set.of("program", "blueprint", "lab", "protocol", "ecosystem", "arena").contains(feature)
                        || !java.util.Set.of("true", "false").contains(args[4])) return false;
                onPlayer(UUID.fromString(args[2]), player -> {
                    var attachment = permissions.computeIfAbsent(player.getUniqueId(), ignored -> player.addAttachment(this));
                    attachment.setPermission("stargenesis." + feature, Boolean.parseBoolean(args[4]));
                    report("PERMISSION " + label + " allowed=" + player.hasPermission("stargenesis." + feature));
                });
            } else if (args[0].equals("seed") && args.length == 2) {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                var plugin = (JavaPlugin) genesis;
                var document = new dev.stargenesis.design.DesignCodec().load(java.nio.file.Files.readString(
                        plugin.getDataFolder().toPath().resolve("menu-fixtures").resolve(label + ".json")));
                Object releases = field(field(genesis, "arenaRulesetMenu"), "releases");
                var seed = releases.getClass().getDeclaredMethod("seedBundled", dev.stargenesis.design.ArenaRuleset.class);
                seed.setAccessible(true); seed.invoke(releases, (dev.stargenesis.design.ArenaRuleset) document);
                report("SEEDED " + label);
            } else return false;
        } catch (Exception failure) { getLogger().log(java.util.logging.Level.SEVERE, "SGMENUREQUEST ERROR " + label, failure); }
        return true;
    }

    private void snapshot(String label, Player player) {
        String title = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(player.getOpenInventory().title());
        Object holder = player.getOpenInventory().getTopInventory().getHolder();
        Object busy = "absent";
        try { if (holder != null) busy = field(holder, "busy"); }
        catch (ReflectiveOperationException ignored) { }
        report("FENCE " + label + " title=" + Base64.getEncoder().encodeToString(title.getBytes(StandardCharsets.UTF_8))
                + " busy=" + busy + " owned=" + org.bukkit.Bukkit.isOwnedByCurrentRegion(player));
    }

    private void onPlayer(UUID owner, java.util.function.Consumer<Player> action) {
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            Player player = getServer().getPlayer(owner);
            if (player == null) throw new IllegalStateException("Player offline");
            player.getScheduler().execute(this, () -> action.accept(player), () -> { }, 1L);
        });
    }
    private ThreadPoolExecutor worker(String domain) {
        var worker = workers.get(domain); if (worker == null) throw new IllegalArgumentException("Unknown domain"); return worker;
    }
    private void report(String message) { getLogger().info("SGMENUREQUEST " + message); }
    @Override public void onDisable() { gates.values().forEach(CountDownLatch::countDown); }
    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(value);
    }
}
