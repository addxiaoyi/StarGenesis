package dev.stargenesis.fixture;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Test-only trusted plugin. Never install on a live server. */
public final class ArenaInputFixture extends JavaPlugin {
    private final Map<UUID, List<AutoCloseable>> held = new HashMap<>();
    private final Map<UUID, List<Runnable>> ingressHeld = new HashMap<>();
    private final Map<UUID, List<AutoCloseable>> submissionHeld = new HashMap<>();

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (command.getName().equals("arenainputquota")) return quota(sender, args);
        if (command.getName().equals("relayingress")) return ingress(sender, args);
        if (command.getName().equals("relaysubmission")) return submission(sender, args);
        if (args.length != 4) return false;
        UUID room = UUID.fromString(args[0]), actor = UUID.fromString(args[1]), other = UUID.fromString(args[2]);
        long tick = Long.parseLong(args[3]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                var genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                var field = genesis.getClass().getDeclaredField("arenaMatches");
                field.setAccessible(true);
                Object service = field.get(genesis);
                var status = method(service.getClass(), "status", UUID.class, UUID.class, Consumer.class);
                // Local operations enqueue for a later global tick: all four permits stay held here.
                for (int i = 0; i < 4; i++) status.invoke(service, room, actor, output(sender, "accepted-" + i));
                var action = Class.forName("dev.stargenesis.sim.ArenaMatchWorld$Action", true, genesis.getClass().getClassLoader());
                var act = method(service.getClass(), "act", UUID.class, UUID.class, long.class, action, Consumer.class);
                act.invoke(service, room, actor, tick, action.getField("WAIT").get(null), output(sender, "blocked-local-action"));
                var grammar = Class.forName("dev.stargenesis.paper.ArenaRelayCommand", true, genesis.getClass().getClassLoader());
                Object relayed = method(grammar, "parse", List.class).invoke(null, List.of("act", room.toString(), Long.toString(tick), "wait"));
                method(service.getClass(), "executeRelayed", UUID.class, grammar, long.class, Consumer.class)
                        .invoke(service, actor, relayed, System.currentTimeMillis() + 30_000, output(sender, "blocked-peer-action"));
                status.invoke(service, room, other, output(sender, "other-player"));
                status.invoke(service, UUID.randomUUID(), other, output(sender, "invalid-room"));
            } catch (Exception failure) {
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Arena input fixture failed", failure);
            }
        });
        return true;
    }

    private boolean submission(CommandSender sender, String[] args) {
        if (args.length < 2 || !List.of("flood", "hold", "release").contains(args[0])) return false;
        UUID actor = UUID.fromString(args[1]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            List<AutoCloseable> acquired = new ArrayList<>();
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object network = field(genesis, "protocolNetwork"), gate = field(network, "relaySubmissions");
                if (args[0].equals("flood")) {
                    if (args.length != 3 || (int) field(gate, "pending") != 0)
                        throw new IllegalStateException("Submission flood requires an idle queue and two actors");
                    UUID other = UUID.fromString(args[2]);
                    if (actor.equals(other)) throw new IllegalStateException("Distinct actors required");
                    var executed = new java.util.concurrent.atomic.AtomicInteger();
                    var rejected = new java.util.concurrent.atomic.AtomicInteger();
                    Method submit = method(network.getClass(), "submitRelay", UUID.class, Runnable.class, Consumer.class);
                    Runnable work = executed::incrementAndGet;
                    Consumer<String> denied = message -> rejected.incrementAndGet();
                    for (int i = 0; i < 2_000; i++) submit.invoke(network, actor, work, denied);
                    int first = (int) field(gate, "pending");
                    submit.invoke(network, other, work, denied);
                    sender.sendMessage("SGSUBMISSION flood | firstPending " + first + " | totalPending "
                            + field(gate, "pending") + " | rejected " + rejected.get() + " | executed " + executed.get());
                    getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
                        try { sender.sendMessage("SGSUBMISSION drained | pending " + field(gate, "pending")
                                + " | executed " + executed.get()); }
                        catch (Exception failure) { sender.sendMessage("SGINPUT ERROR " + failure); }
                    }, 3);
                } else if (args[0].equals("hold")) {
                    if (submissionHeld.containsKey(actor) || submissionHeld.size() >= 8)
                        throw new IllegalStateException("Submission permits already held or fixture full");
                    Method acquire = method(gate.getClass(), "tryAcquire", UUID.class);
                    for (int i = 0; i < 4; i++) {
                        Object permit = acquire.invoke(gate, actor);
                        if (permit == null) throw new IllegalStateException("Could not hold four submission permits");
                        acquired.add((AutoCloseable) permit);
                    }
                    submissionHeld.put(actor, List.copyOf(acquired));
                    sender.sendMessage("SGSUBMISSION hold | pending " + field(gate, "pending"));
                } else {
                    List<AutoCloseable> permits = submissionHeld.remove(actor);
                    if (permits == null) throw new IllegalStateException("No submission permits held");
                    for (AutoCloseable permit : permits) permit.close();
                    sender.sendMessage("SGSUBMISSION release | pending " + field(gate, "pending"));
                }
            } catch (Exception failure) {
                for (AutoCloseable permit : acquired) try { permit.close(); } catch (Exception ignored) { }
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Relay submission fixture failed", failure);
            }
        });
        return true;
    }

    private boolean ingress(CommandSender sender, String[] args) {
        if (args.length < 1 || !List.of("flood", "hold", "status", "release").contains(args[0])) return false;
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            Map<UUID, List<Runnable>> acquired = new HashMap<>();
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object network = field(genesis, "protocolNetwork"), gate = field(network, "relayIngress");
                Class<?> frame = Class.forName("dev.stargenesis.paper.ProtocolRelayProxyFrame", true, genesis.getClass().getClassLoader());
                byte[] payload = new byte[8192];
                java.nio.ByteBuffer.wrap(payload).putInt(0x53474143); // Arena prefix, deliberately invalid HMAC.
                byte[] encoded = (byte[]) method(frame, "encode", byte[].class).invoke(null, (Object) payload);
                Method submit = method(gate.getClass(), "submit", UUID.class, byte[].class, Consumer.class, Consumer.class);
                if (args[0].equals("flood")) {
                    if (args.length != 3 || (int) field(gate, "pending") != 0) throw new IllegalStateException("Flood requires idle ingress and two carriers");
                    var first = getServer().getPlayer(UUID.fromString(args[1]));
                    var other = getServer().getPlayer(UUID.fromString(args[2]));
                    if (first == null || other == null || first.equals(other)) throw new IllegalStateException("Two live carriers required");
                    Method receive = method(network.getClass(), "onPluginMessageReceived", String.class, org.bukkit.entity.Player.class, byte[].class);
                    for (int i = 0; i < 2_000; i++) receive.invoke(network, "BungeeCord", first, encoded);
                    int firstPending = (int) field(gate, "pending");
                    receive.invoke(network, "BungeeCord", other, encoded);
                    sender.sendMessage("SGINGRESS flood | firstPending " + firstPending + " | totalPending " + field(gate, "pending"));
                    getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
                        try { sender.sendMessage("SGINGRESS drained | pending " + field(gate, "pending")); }
                        catch (Exception failure) { sender.sendMessage("SGINPUT ERROR " + failure); }
                    }, 3);
                } else if (args[0].equals("hold")) {
                    if (!ingressHeld.isEmpty()) throw new IllegalStateException("Ingress permits already held");
                    var players = List.copyOf(getServer().getOnlinePlayers());
                    if (players.isEmpty() || players.size() > 8) throw new IllegalStateException("Fixture carrier count out of bounds");
                    for (var player : players) {
                        List<Runnable> tasks = new ArrayList<>();
                        acquired.put(player.getUniqueId(), tasks);
                        for (int i = 0; i < 16; i++) {
                            boolean accepted = (boolean) submit.invoke(gate, player.getUniqueId(), encoded,
                                    (Consumer<Runnable>) tasks::add, (Consumer<byte[]>) ignored -> { });
                            if (!accepted) throw new IllegalStateException("Could not hold 16 ingress permits per carrier");
                        }
                    }
                    ingressHeld.putAll(acquired);
                    sender.sendMessage("SGINGRESS HOLD | carriers " + ingressHeld.size());
                } else if (args[0].equals("release")) {
                    ingressHeld.values().forEach(tasks -> tasks.forEach(Runnable::run));
                    ingressHeld.clear();
                    sender.sendMessage("SGINGRESS RELEASE | pending " + field(gate, "pending"));
                } else {
                    synchronized (gate) {
                        long seen = Long.MIN_VALUE;
                        int count = 0;
                        for (UUID carrier : ingressHeld.keySet()) {
                            Object state = ((Map<?, ?>) field(gate, "carriers")).get(carrier);
                            count += (int) field(state, "pending");
                            seen = Math.max(seen, (long) field(state, "lastSeen"));
                        }
                        sender.sendMessage("SGINGRESS status | pending " + count + " | seen " + seen);
                    }
                }
            } catch (Exception failure) {
                acquired.values().forEach(tasks -> tasks.forEach(Runnable::run));
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Relay ingress fixture failed", failure);
            }
        });
        return true;
    }

    private boolean quota(CommandSender sender, String[] args) {
        if (args.length != 2 || !List.of("hold", "release", "status").contains(args[0])) return false;
        UUID actor = UUID.fromString(args[1]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            List<AutoCloseable> acquired = new ArrayList<>();
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object gate = field(field(genesis, "arenaMatches"), "requests");
                if (args[0].equals("hold")) {
                    if (held.containsKey(actor) || held.size() >= 8) throw new IllegalStateException("Fixture hold already exists or is full");
                    Method acquire = method(gate.getClass(), "tryAcquire", UUID.class);
                    for (int i = 0; i < 4; i++) {
                        Object permit = acquire.invoke(gate, actor);
                        if (permit == null) throw new IllegalStateException("Fixture could not reserve four permits");
                        acquired.add((AutoCloseable) permit);
                    }
                    held.put(actor, List.copyOf(acquired));
                    sender.sendMessage("SGINPUT QUOTA " + actor + " | HOLD 4");
                } else if (args[0].equals("release")) {
                    List<AutoCloseable> permits = held.remove(actor);
                    if (permits == null) throw new IllegalStateException("Fixture has no held permits");
                    for (AutoCloseable permit : permits) permit.close();
                    sender.sendMessage("SGINPUT QUOTA " + actor + " | RELEASE " + permits.size());
                } else {
                    // Use the same monitor as admission and completion, including the cluster IO worker.
                    synchronized (gate) {
                        Object quota = ((Map<?, ?>) field(gate, "actors")).get(actor);
                        sender.sendMessage("SGINPUT QUOTA " + actor + " | pending " + field(quota, "pending")
                                + " | seen " + field(quota, "lastSeen"));
                    }
                }
            } catch (Exception failure) {
                for (AutoCloseable permit : acquired) try { permit.close(); } catch (Exception ignored) { }
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Arena quota fixture failed", failure);
            }
        });
        return true;
    }

    @Override public void onDisable() {
        for (List<AutoCloseable> permits : submissionHeld.values())
            for (AutoCloseable permit : permits) try { permit.close(); } catch (Exception ignored) { }
        submissionHeld.clear();
        ingressHeld.values().forEach(tasks -> tasks.forEach(Runnable::run));
        ingressHeld.clear();
        for (List<AutoCloseable> permits : held.values())
            for (AutoCloseable permit : permits) try { permit.close(); } catch (Exception ignored) { }
        held.clear();
    }

    private static Object field(Object target, String name) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws Exception {
        Method method = type.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    private static Consumer<String> output(CommandSender sender, String tag) {
        return response -> sender.sendMessage("SGINPUT " + tag + " | " + (response == null ? "RETRY" : response));
    }
}
