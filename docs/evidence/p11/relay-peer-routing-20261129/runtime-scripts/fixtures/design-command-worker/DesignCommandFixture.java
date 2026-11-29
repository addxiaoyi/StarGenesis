package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Console-only bounded slow I/O and command admission probes for disposable servers. */
public final class DesignCommandFixture extends JavaPlugin {
    private Delay delay;
    private record Delay(String label, String store, String stage, long millis, Player observer) { }

    @Override public void onEnable() {
        try {
            Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
            Object publisher = field(genesis, "designTrust"), reviewer = field(genesis, "arenaReviewTrust");
            Object archive = field(genesis, "importedDesigns"), menu = field(genesis, "arenaRulesetMenu");
            Object reviews = field(menu, "reviews"), releases = field(menu, "releases");
            Class<?> trustGate = define(field(publisher, "storage"), "DesignCommandTrustGate");
            Class<?> designGate = define(field(archive, "storage"), "DesignCommandStorageGate");
            install(publisher, "publisher", trustGate); install(reviewer, "reviewer", trustGate);
            install(archive, "archive", designGate); install(reviews, "reviews", designGate); install(releases, "releases", designGate);
        } catch (Exception failure) { throw new IllegalStateException("Cannot install design command diagnostic", failure); }
    }

    private Class<?> define(Object storage, String name) throws Exception {
        try (var input = getResource("gate/" + name + ".bin")) {
            if (input == null) throw new IllegalStateException("Missing gate: " + name);
            return MethodHandles.privateLookupIn(storage.getClass(), MethodHandles.lookup()).defineClass(input.readAllBytes());
        }
    }

    private void install(Object service, String name, Class<?> gate) throws Exception {
        Object storage = field(service, "storage");
        BiConsumer<String, Path> callback = (stage, path) -> hold(name, stage, path);
        Field operations = storage.getClass().getDeclaredField("operations"); operations.setAccessible(true);
        operations.set(storage, gate.getConstructor(BiConsumer.class).newInstance(callback));
    }

    private void hold(String store, String stage, Path path) {
        Delay active;
        synchronized (this) {
            if (delay == null || !delay.store.equals(store) || !delay.stage.equals(stage)) return;
            Set<String> callers = Set.of("dev.stargenesis.paper.StarGenesisPlugin", "dev.stargenesis.paper.DesignAdminCommands",
                    "dev.stargenesis.paper.DesignLibraryCommands", "dev.stargenesis.paper.ArenaReviewCommands",
                    "dev.stargenesis.paper.ArenaReviewRecoveryCommands", "dev.stargenesis.paper.ArenaRulesetMenu");
            if (StackWalker.getInstance().walk(frames -> frames.noneMatch(frame -> callers.contains(frame.getClassName())))) return;
            active = delay; delay = null;
        }
        getLogger().info("SGDESIGNWORKER HELD " + active.label + " store=" + store + " stage=" + stage
                + " global=" + org.bukkit.Bukkit.isGlobalTickThread() + " thread=" + Thread.currentThread().getName()
                + " delay_ms=" + active.millis + " file=" + path.getFileName());
        getServer().getGlobalRegionScheduler().execute(this, () -> getLogger().info("SGDESIGNWORKER HEARTBEAT " + active.label));
        active.observer.getScheduler().execute(this,
                () -> getLogger().info("SGDESIGNWORKER ENTITY " + active.label + " owned=" + org.bukkit.Bukkit.isOwnedByCurrentRegion(active.observer)), () -> {}, 1L);
        try { Thread.sleep(active.millis); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
        getLogger().info("SGDESIGNWORKER RELEASED " + active.label);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (args.length == 6 && args[0].equals("arm")) {
            String tag = args[1], store = args[2], stage = args[3]; long millis = Long.parseLong(args[4]); UUID observer = UUID.fromString(args[5]);
            if (!tag.matches("[a-z0-9-]{1,32}") || !Set.of("publisher","reviewer","archive","reviews","releases").contains(store)
                    || !Set.of("read","write","remove").contains(stage) || millis < 1 || millis > 35000) return false;
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                Player player = getServer().getPlayer(observer); if (player == null) throw new IllegalStateException("Observer offline");
                synchronized (this) { if (delay != null) throw new IllegalStateException("Delay already armed"); delay = new Delay(tag,store,stage,millis,player); }
                getLogger().info("SGDESIGNWORKER ARMED " + tag);
            });
        } else if (args.length == 4 && args[0].equals("permission")) {
            UUID actor = UUID.fromString(args[1]); String permission = args[2]; boolean allowed = Boolean.parseBoolean(args[3]);
            if (!Set.of("stargenesis.design.admin", "stargenesis.arena.review").contains(permission)) return false;
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                Player player = getServer().getPlayer(actor); if (player == null) throw new IllegalStateException("Actor offline");
                player.getScheduler().execute(this, () -> {
                    player.addAttachment(this, permission, allowed);
                    getLogger().info("SGDESIGNWORKER PERMISSION " + actor + " " + permission + "=" + allowed);
                }, () -> {}, 1L);
            });
        } else if (args.length == 3 && args[0].equals("batch")) {
            String identity = args[1];
            if (args[2].length() > 16000) return false;
            String[] commands = new String(Base64.getDecoder().decode(args[2]), StandardCharsets.UTF_8).split("\n");
            if (commands.length > 16 || java.util.Arrays.stream(commands).anyMatch(value -> !value.startsWith("genesis "))) return false;
            getServer().getGlobalRegionScheduler().execute(this, () -> {
                if (identity.equals("console")) {
                    for (String text : commands) getServer().dispatchCommand(getServer().getConsoleSender(), text);
                } else {
                    Player player = getServer().getPlayer(UUID.fromString(identity)); if (player == null) throw new IllegalStateException("Actor offline");
                    player.getScheduler().execute(this, () -> { for (String text : commands) player.performCommand(text); }, () -> {}, 1L);
                }
            });
        } else return false;
        return true;
    }

    private static Object field(Object value, String name) throws ReflectiveOperationException {
        Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(value);
    }
}
