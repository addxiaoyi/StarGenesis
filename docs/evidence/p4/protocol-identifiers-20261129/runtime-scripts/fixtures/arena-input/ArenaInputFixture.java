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
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/** Test-only trusted plugin. Never install on a live server. */
public final class ArenaInputFixture extends JavaPlugin {
    private final Map<UUID, List<AutoCloseable>> held = new HashMap<>();
    private final Map<UUID, List<Runnable>> ingressHeld = new HashMap<>();
    private final Map<UUID, List<AutoCloseable>> submissionHeld = new HashMap<>();
    private final Map<UUID, List<AutoCloseable>> factoryHeld = new HashMap<>();
    private final Map<UUID, List<AutoCloseable>> ecologyHeld = new HashMap<>();
    private final Map<String, List<AutoCloseable>> protocolHeld = new HashMap<>();
    private volatile boolean observeAcknowledgements;
    private volatile boolean observePeerResponses;

    @Override public void onEnable() {
        getServer().getMessenger().registerIncomingPluginChannel(this, "BungeeCord", (channel, player, frame) -> {
            if (!observeAcknowledgements && !observePeerResponses) return;
            try (var input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(frame))) {
                if (!input.readUTF().equals("sg:relay")) return;
                int length = input.readUnsignedShort();
                if (length < 4 || length > 8192 || length != input.available()) return;
                byte[] payload = input.readNBytes(length);
                int magic = java.nio.ByteBuffer.wrap(payload).getInt();
                if (observeAcknowledgements && magic == 0x53475241 && length <= 256)
                    getLogger().info("SGPROTOCOL ACK " + java.util.Base64.getEncoder().encodeToString(payload));
                if (observePeerResponses && (magic == 0x53474643 || magic == 0x53474143))
                    getLogger().info("SGPEER PACKET " + java.util.Base64.getEncoder().encodeToString(payload));
            } catch (java.io.IOException ignored) { }
        });
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) return false;
        if (command.getName().equals("protocolackobserve")) {
            observeAcknowledgements = true;
            sender.sendMessage("SGPROTOCOL observing acknowledgements"); return true;
        }
        if (command.getName().equals("peerresponseobserve")) {
            observePeerResponses = true;
            sender.sendMessage("SGPEER observing packets"); return true;
        }
        if (command.getName().equals("arenaqueryfixtures")) return queryFixtures(sender, args);
        if (command.getName().equals("arenainputquota")) return quota(sender, args);
        if (command.getName().equals("relayingress")) return ingress(sender, args);
        if (command.getName().equals("relaysubmission")) return submission(sender, args);
        if (command.getName().equals("protocoltasks")) return protocolTasks(sender, args);
        if (command.getName().equals("protocoloutboxsend")) return protocolOutboxSend(sender, args);
        if (command.getName().equals("factoryinputquota")) {
            if (args.length == 3 && args[0].equals("flood")) return factoryFlood(sender, args);
            return quota(sender, args, "factoryService", "SGFACTORY QUOTA ", factoryHeld);
        }
        if (command.getName().equals("ecologyinputquota")) {
            if (args.length == 3 && args[0].equals("flood")) return ecologyFlood(sender, args);
            return quota(sender, args, "sharedEcology", "SGECOLOGY QUOTA ", ecologyHeld);
        }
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
                // Replies return on a later global tick, retaining all four admission permits here.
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

    /** Populate only an empty isolated local room service; all normal queries still use production commands. */
    private boolean queryFixtures(CommandSender sender, String[] args) {
        if (args.length != 1 || !args[0].equals("seed")) return false;
        withRoomWorker(sender, (genesis, service) -> {
            try {
                Object releases = field(service, "releases");
                @SuppressWarnings("unchecked") Map<UUID, Object> rooms = (Map<UUID, Object>) field(service, "rooms");
                if (field(service, "cluster") != null || !rooms.isEmpty())
                    throw new IllegalStateException("Query fixtures require an empty non-cluster room service");
                var teams = new ArrayList<dev.stargenesis.design.ArenaRuleset.Team>();
                for (int team = 0; team < 8; team++) {
                    var spawns = new ArrayList<dev.stargenesis.design.ArenaRuleset.Cell>();
                    for (int unit = 0; unit < 8; unit++) spawns.add(new dev.stargenesis.design.ArenaRuleset.Cell(120 + unit, 120 + team));
                    teams.add(new dev.stargenesis.design.ArenaRuleset.Team("t" + team + "x".repeat(22), spawns));
                }
                UUID author = new UUID(0, 700);
                var metadata = new dev.stargenesis.api.design.DesignMetadata(
                        new dev.stargenesis.api.design.DesignId("n".repeat(32) + ":" + "d".repeat(95)),
                        2, "999999.999999.999999", author, "synthetic query fixture", List.of(), "",
                        new dev.stargenesis.api.design.DesignPermissions(true, true, java.util.Set.of()));
                var unsigned = new dev.stargenesis.design.ArenaRuleset(metadata, 128, 128, 16, 64,
                        new dev.stargenesis.design.ArenaRuleset.Layout(List.of(), teams,
                                List.of(new dev.stargenesis.design.ArenaRuleset.Cell(119, 127))),
                        new dev.stargenesis.design.ArenaRuleset.Victory(dev.stargenesis.design.ArenaRuleset.Combination.ANY,
                                List.of(new dev.stargenesis.design.ArenaRuleset.Condition(
                                        dev.stargenesis.design.ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1))));
                var codec = new dev.stargenesis.design.DesignCodec();
                var rules = (dev.stargenesis.design.ArenaRuleset) codec.load(codec.writeEdited(unsigned, author));
                method(releases.getClass(), "publish", dev.stargenesis.api.design.DesignDocument.class, UUID.class)
                        .invoke(releases, rules, author);
                Class<?> roomClass = Class.forName("dev.stargenesis.paper.ArenaRoom", true, genesis.getClass().getClassLoader());
                var constructor = roomClass.getDeclaredConstructor(UUID.class, UUID.class, dev.stargenesis.design.ArenaRuleset.class);
                constructor.setAccessible(true);
                Method save = method(service.getClass(), "saveRoom", roomClass);
                for (int i = 0; i < 256; i++) {
                    UUID id = new UUID(0, 10_000 + i);
                    Object room = constructor.newInstance(id, new UUID(0, 20_000 + i), rules);
                    if (i == 255) {
                        Method join = method(roomClass, "join", UUID.class, String.class);
                        int seat = 0;
                        for (var team : rules.layout().teams()) for (int unit = 1; unit <= team.spawns().size(); unit++) {
                            UUID player = seat == 0 ? new UUID(0, 20_000 + i) : new UUID(0, 30_000 + seat);
                            join.invoke(room, player, team.id() + ":" + unit);
                            seat++;
                        }
                    }
                    save.invoke(service, room);
                    rooms.put(id, room);
                }
                sender.sendMessage("SGVIEWS seeded | rooms " + rooms.size() + " | hash " + rules.metadata().hash());
            } catch (Throwable failure) {
                sender.sendMessage("SGVIEWS failed | " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Query fixture failed", failure);
            }
        });
        return true;
    }

    private void withRoomWorker(CommandSender sender, java.util.function.BiConsumer<JavaPlugin, Object> action) {
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                JavaPlugin genesis = (JavaPlugin) getServer().getPluginManager().getPlugin("StarGenesis");
                Object service = field(genesis, "arenaMatches");
                ((java.util.concurrent.Executor) field(service, "worker")).execute(() -> action.accept(genesis, service));
            } catch (Exception failure) {
                sender.sendMessage("SGVIEWS failed | " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Query worker fixture failed", failure);
            }
        });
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
        return quota(sender, args, "arenaMatches", "SGINPUT QUOTA ", held);
    }

    private boolean quota(CommandSender sender, String[] args, String serviceName, String prefix,
                          Map<UUID, List<AutoCloseable>> permitsHeld) {
        if (args.length != 2 || !List.of("hold", "release", "status").contains(args[0])) return false;
        UUID actor = UUID.fromString(args[1]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            List<AutoCloseable> acquired = new ArrayList<>();
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object gate = field(field(genesis, serviceName), "requests");
                if (args[0].equals("hold")) {
                    if (permitsHeld.containsKey(actor) || permitsHeld.size() >= 8) throw new IllegalStateException("Fixture hold already exists or is full");
                    Method acquire = method(gate.getClass(), "tryAcquire", UUID.class);
                    for (int i = 0; i < 4; i++) {
                        Object permit = acquire.invoke(gate, actor);
                        if (permit == null) throw new IllegalStateException("Fixture could not reserve four permits");
                        acquired.add((AutoCloseable) permit);
                    }
                    permitsHeld.put(actor, List.copyOf(acquired));
                    sender.sendMessage(prefix + actor + " | HOLD 4");
                } else if (args[0].equals("release")) {
                    List<AutoCloseable> permits = permitsHeld.remove(actor);
                    if (permits == null) throw new IllegalStateException("Fixture has no held permits");
                    for (AutoCloseable permit : permits) permit.close();
                    sender.sendMessage(prefix + actor + " | RELEASE " + permits.size());
                } else {
                    // Use the same monitor as admission and completion, including the cluster IO worker.
                    synchronized (gate) {
                        Object quota = ((Map<?, ?>) field(gate, "actors")).get(actor);
                        sender.sendMessage(prefix + actor + " | pending " + field(quota, "pending")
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

    private boolean factoryFlood(CommandSender sender, String[] args) {
        UUID actor = UUID.fromString(args[1]), other = UUID.fromString(args[2]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object service = field(genesis, "factoryService"), gate = field(service, "requests");
                if (actor.equals(other) || (int) field(gate, "pending") != 0)
                    throw new IllegalStateException("Factory flood requires idle queue and two actors");
                Class<?> packet = Class.forName("dev.stargenesis.paper.FactoryRelayPacket", true, genesis.getClass().getClassLoader());
                Method request = method(packet, "request", String.class, String.class, UUID.class, UUID.class, List.class);
                Method local = method(service.getClass(), "execute", UUID.class, String[].class, Consumer.class);
                Method remote = method(service.getClass(), "executeRelayed", packet, Consumer.class);
                Method menu = method(service.getClass(), "inspectOrganization", UUID.class, Consumer.class, Consumer.class);
                var completed = new java.util.concurrent.atomic.AtomicInteger();
                var rejected = new java.util.concurrent.atomic.AtomicInteger();
                Consumer<String> reply = value -> {
                    if (value == null || value.contains("队列繁忙")) rejected.incrementAndGet();
                    else completed.incrementAndGet();
                };
                for (int i = 0; i < 2_000; i++) {
                    switch (i % 3) {
                        case 0 -> local.invoke(service, actor, new String[] {"status"}, reply);
                        case 1 -> menu.invoke(service, actor, (Consumer<Object>) view -> completed.incrementAndGet(), reply);
                        default -> remote.invoke(service,
                                request.invoke(null, "fixture_source", "fixture_target", UUID.randomUUID(), actor, List.of("status")), reply);
                    }
                }
                int first = (int) field(gate, "pending");
                local.invoke(service, other, new String[] {"status"}, reply);
                sender.sendMessage("SGFACTORY flood | firstPending " + first + " | totalPending " + field(gate, "pending")
                        + " | rejected " + rejected.get() + " | completed " + completed.get());
                getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
                    try { sender.sendMessage("SGFACTORY drained | pending " + field(gate, "pending")
                            + " | completed " + completed.get()); }
                    catch (Exception failure) { sender.sendMessage("SGINPUT ERROR " + failure); }
                }, 3);
            } catch (Exception failure) {
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Factory input fixture failed", failure);
            }
        });
        return true;
    }

    private boolean ecologyFlood(CommandSender sender, String[] args) {
        UUID actor = UUID.fromString(args[1]), other = UUID.fromString(args[2]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                Object genesis = getServer().getPluginManager().getPlugin("StarGenesis");
                Object service = field(genesis, "sharedEcology"), gate = field(service, "requests");
                if (actor.equals(other) || (int) field(gate, "pending") != 0)
                    throw new IllegalStateException("Ecology flood requires idle queue and two actors");
                Method local = method(service.getClass(), "execute", UUID.class, String[].class, Consumer.class);
                Method menu = method(service.getClass(), "inspect", UUID.class, Consumer.class, Consumer.class);
                var completed = new java.util.concurrent.atomic.AtomicInteger();
                var rejected = new java.util.concurrent.atomic.AtomicInteger();
                Consumer<String> reply = value -> {
                    if (value.contains("队列繁忙")) rejected.incrementAndGet();
                    else completed.incrementAndGet();
                };
                for (int i = 0; i < 2_000; i++) {
                    if (i % 2 == 0) local.invoke(service, actor, new String[] {"list"}, reply);
                    else menu.invoke(service, actor, (Consumer<Object>) view -> completed.incrementAndGet(), reply);
                }
                int first = (int) field(gate, "pending");
                local.invoke(service, other, new String[] {"list"}, reply);
                sender.sendMessage("SGECOLOGY flood | firstPending " + first + " | totalPending " + field(gate, "pending")
                        + " | rejected " + rejected.get() + " | completed " + completed.get());
                getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
                    try { sender.sendMessage("SGECOLOGY drained | pending " + field(gate, "pending")
                            + " | completed " + completed.get()); }
                    catch (Exception failure) { sender.sendMessage("SGINPUT ERROR " + failure); }
                }, 3);
            } catch (Exception failure) {
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Ecology input fixture failed", failure);
            }
        });
        return true;
    }

    private boolean protocolOutboxSend(CommandSender sender, String[] args) {
        if (args.length != 2 || args[1].length() > 11_000) return false;
        byte[] packet = java.util.Base64.getDecoder().decode(args[1]);
        if (packet.length < 64 || packet.length > 8192) return false;
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            try {
                Object network = field(getServer().getPluginManager().getPlugin("StarGenesis"), "protocolNetwork");
                boolean sent = (boolean) method(network.getClass(), "forwardTrustedServer", String.class, byte[].class)
                        .invoke(network, args[0], packet);
                sender.sendMessage("SGPROTOCOL outbox retransmit | scheduled " + sent);
            } catch (Exception failure) {
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Protocol outbox fixture failed", failure);
            }
        });
        return true;
    }

    private boolean protocolTasks(CommandSender sender, String[] args) {
        if (args.length < 3 || !List.of("submissions", "recipients", "forwarding", "notifications").contains(args[0])
                || !List.of("hold", "release", "flood").contains(args[1])) return false;
        String gateName = args[0], verb = args[1];
        UUID actor = UUID.fromString(args[2]);
        getServer().getGlobalRegionScheduler().execute(this, () -> {
            List<AutoCloseable> acquired = new ArrayList<>();
            try {
                Object network = field(getServer().getPluginManager().getPlugin("StarGenesis"), "protocolNetwork");
                Object tasks = field(network, "tasks"), gate = field(tasks, gateName);
                int limit = List.of("forwarding", "notifications").contains(gateName) ? 16 : 4;
                String key = gateName + ":" + actor;
                if (verb.equals("hold")) {
                    if (protocolHeld.containsKey(key) || protocolHeld.size() >= 8) throw new IllegalStateException("Quota already held");
                    for (int i = 0; i < limit; i++) {
                        Object permit = method(gate.getClass(), "tryAcquire", UUID.class).invoke(gate, actor);
                        if (permit == null) throw new IllegalStateException("Cannot acquire " + limit + " permits");
                        acquired.add((AutoCloseable) permit);
                    }
                    protocolHeld.put(key, List.copyOf(acquired));
                } else if (verb.equals("release")) {
                    var permits = protocolHeld.remove(key);
                    if (permits == null) throw new IllegalStateException("Quota not held");
                    for (var permit : permits) permit.close();
                } else {
                    if (args.length != 4 || (int) field(gate, "pending") != 0) throw new IllegalStateException("Idle gate and two actors required");
                    UUID other = UUID.fromString(args[3]);
                    if (actor.equals(other)) throw new IllegalStateException("Distinct actors required");
                    List<Runnable> entityWork = new ArrayList<>(), globalWork = new ArrayList<>();
                    BiPredicate<Runnable, Runnable> schedule = (work, cancel) -> { entityWork.add(work); return true; };
                    var executed = new java.util.concurrent.atomic.AtomicInteger();
                    Runnable operation = executed::incrementAndGet;
                    Consumer<Runnable> globalSchedule = globalWork::add;
                    Supplier<Runnable> preparation = () -> operation;
                    Method local = method(tasks.getClass(), "local", UUID.class, UUID.class, BiPredicate.class,
                            Supplier.class, Consumer.class, Runnable.class);
                    String operationName = switch (gateName) { case "forwarding" -> "forward"; case "notifications" -> "notify"; default -> "receive"; };
                    Method submit = method(tasks.getClass(), operationName, UUID.class, BiPredicate.class, Runnable.class);
                    int rejected = 0;
                    for (int i = 0; i < 2_000; i++) {
                        boolean accepted = gateName.equals("submissions")
                                ? (boolean) local.invoke(tasks, actor, other, schedule, preparation, globalSchedule, (Runnable) () -> { })
                                : gateName.equals("recipients") && i % 2 == 0
                                ? (boolean) local.invoke(tasks, other, actor, schedule, preparation, globalSchedule, (Runnable) () -> { })
                                : (boolean) submit.invoke(tasks, actor, schedule, operation);
                        if (!accepted) rejected++;
                    }
                    int first = (int) field(gate, "pending");
                    if (gateName.equals("submissions")) local.invoke(tasks, other, actor, schedule, preparation, globalSchedule, (Runnable) () -> { });
                    else submit.invoke(tasks, other, schedule, operation);
                    sender.sendMessage("SGPROTOCOL " + gateName + " flood | firstPending " + first
                            + " | totalPending " + field(gate, "pending") + " | rejected " + rejected + " | executed " + executed.get());
                    entityWork.forEach(Runnable::run);
                    globalWork.forEach(Runnable::run);
                    sender.sendMessage("SGPROTOCOL " + gateName + " drained | pending " + field(gate, "pending")
                            + " | executed " + executed.get());
                    return;
                }
                sender.sendMessage("SGPROTOCOL " + gateName + " " + verb + " | pending " + field(gate, "pending"));
            } catch (Exception failure) {
                for (var permit : acquired) try { permit.close(); } catch (Exception ignored) { }
                sender.sendMessage("SGINPUT ERROR " + failure);
                getLogger().log(java.util.logging.Level.SEVERE, "Protocol task fixture failed", failure);
            }
        });
        return true;
    }

    @Override public void onDisable() {
        for (var permits : protocolHeld.values())
            for (var permit : permits) try { permit.close(); } catch (Exception ignored) { }
        protocolHeld.clear();
        for (List<AutoCloseable> permits : ecologyHeld.values())
            for (AutoCloseable permit : permits) try { permit.close(); } catch (Exception ignored) { }
        ecologyHeld.clear();
        for (List<AutoCloseable> permits : factoryHeld.values())
            for (AutoCloseable permit : permits) try { permit.close(); } catch (Exception ignored) { }
        factoryHeld.clear();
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
