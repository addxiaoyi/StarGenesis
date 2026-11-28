package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRuleset.Cell;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Packaged-artifact snapshot/copy/turn comparisons without a running Minecraft server. */
public final class ArenaSnapshotProbe {
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[1]);
        if (args[0].equals("fixtures")) {
            Files.createDirectory(path);
            DesignCodec codec = new DesignCodec();
            ArenaRuleset starter;
            try (var input = ArenaSnapshotProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
                starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            for (String kind : List.of("starter", "dense")) {
                ArenaRuleset rules = kind.equals("starter") ? starter : dense(starter, codec);
                Files.writeString(path.resolve(kind + ".json"), codec.write(rules));
                ArenaRoom room = new ArenaRoom(id(1000), id(1), rules);
                int player = 1;
                for (String slot : room.slots().stream().sorted().toList()) room.join(id(player++), slot);
                writeRoom(path.resolve(kind + "-lobby.match"), room);
                room.start(id(1), 0);
                for (long tick = 1; tick <= rules.durationSteps(); tick++) {
                    room.expire(tick * ArenaRoom.TURN_NANOS);
                    if (tick == 16) writeRoom(path.resolve(kind + "-active.match"), room);
                }
                writeRoom(path.resolve(kind + "-terminal.match"), room);
            }
            return;
        }
        if (args[0].equals("trace")) {
            Path output = Path.of(args[2]); Files.createDirectory(output);
            for (String kind : List.of("starter", "dense")) {
                ArenaRuleset rules = (ArenaRuleset) new DesignCodec().load(Files.readString(path.resolve(kind + ".json")));
                for (String phase : List.of("lobby", "active", "terminal")) {
                    ArenaRoom original = readRoom(path.resolve(kind + "-" + phase + ".match"), rules);
                    String prefix = kind + "-" + phase;
                    writeRoom(output.resolve(prefix + "-restored.match"), original);
                    Files.writeString(output.resolve(prefix + "-restored.view"), original.snapshot().toString() + "\n");
                    ArenaRoom copy = original.copy();
                    if (phase.equals("lobby")) copy.start(copy.host(), 0);
                    if (phase.equals("active")) {
                        copy.submit(copy.host(), copy.tick(), Action.WAIT, 0);
                        writeRoom(output.resolve(prefix + "-pending.match"), copy);
                        // A rejected candidate must leave both the pending state and the source alone.
                        try { copy.submit(copy.host(), copy.tick() + 1, Action.WAIT, 0); throw new AssertionError("Stale tick accepted"); }
                        catch (IllegalStateException expected) { }
                        copy = ArenaRoom.restore(ArenaRoomCheckpointCodec.decode(ArenaRoomCheckpointCodec.encode(copy.checkpoint())), rules, 0);
                        copy.expire(ArenaRoom.TURN_NANOS);
                    }
                    if (phase.equals("terminal")) {
                        try { copy.submit(copy.host(), copy.tick(), Action.WAIT, 0); throw new AssertionError("Terminal action accepted"); }
                        catch (IllegalStateException expected) { }
                    }
                    writeRoom(output.resolve(prefix + "-copy.match"), copy);
                    Files.writeString(output.resolve(prefix + "-copy.view"), copy.snapshot().toString() + "\n");
                    writeRoom(output.resolve(prefix + "-source.match"), original);
                }
            }
            return;
        }
        if (!args[0].equals("bench")) throw new IllegalArgumentException("Unknown mode");
        String kind = args[2], operation = args[3];
        int warmup = Integer.parseInt(args[4]), rounds = Integer.parseInt(args[5]), iterations = Integer.parseInt(args[6]);
        ArenaRuleset rules = (ArenaRuleset) new DesignCodec().load(Files.readString(path.resolve(kind + ".json")));
        ArenaRoom room = readRoom(path.resolve(kind + "-active.match"), rules);
        ThreadMXBean allocation = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        allocation.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        for (int i = 0; i < warmup; i++) operation(room, operation);
        System.out.printf("{\"java\":\"%s\",\"fixture\":\"%s\",\"operation\":\"%s\",\"warmup\":%d,\"iterations\":%d,\"samples\":[%n",
                System.getProperty("java.runtime.version"), kind, operation, warmup, iterations);
        for (int round = 0; round < rounds; round++) {
            long bytes = allocation.getThreadAllocatedBytes(thread), started = System.nanoTime();
            for (int i = 0; i < iterations; i++) operation(room, operation);
            long elapsed = System.nanoTime() - started, allocated = allocation.getThreadAllocatedBytes(thread) - bytes;
            System.out.printf(Locale.ROOT, "%s{\"round\":%d,\"ns_per_operation\":%.3f,\"bytes_per_operation\":%.3f}%n",
                    round == 0 ? "" : ",", round, (double) elapsed / iterations, (double) allocated / iterations);
        }
        System.out.println("]}");
    }

    private static void operation(ArenaRoom room, String operation) {
        switch (operation) {
            case "snapshot" -> sink = room.snapshot();
            case "copy" -> sink = room.copy().checkpoint();
            case "pending" -> {
                ArenaRoom copy = room.copy(); copy.submit(copy.host(), copy.tick(), Action.WAIT, 0); sink = copy.checkpoint();
            }
            case "timeout" -> {
                ArenaRoom copy = room.copy(); copy.expire(ArenaRoom.TURN_NANOS); sink = copy.checkpoint();
            }
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private static ArenaRuleset dense(ArenaRuleset starter, DesignCodec codec) {
        List<Cell> obstacles = new ArrayList<>(), objectives = new ArrayList<>();
        List<ArenaRuleset.Team> teams = new ArrayList<>();
        for (int y = 16; y < 32; y++) for (int x = 0; x < 32; x++) obstacles.add(new Cell(x, y));
        for (int x = 8; x < 24; x++) objectives.add(new Cell(x, 8));
        for (int team = 0; team < 8; team++) {
            List<Cell> spawns = new ArrayList<>();
            for (int i = 0; i < 8; i++) spawns.add(new Cell(team * 4 + i % 4, i / 4 * 2));
            teams.add(new ArenaRuleset.Team("team" + team, spawns));
        }
        var draft = new ArenaRuleset(starter.metadata(), 32, 32, 64, 64,
                new ArenaRuleset.Layout(obstacles, teams, objectives), starter.victory());
        return (ArenaRuleset) codec.load(codec.writeEdited(draft, starter.metadata().author()));
    }

    private static ArenaRoom readRoom(Path path, ArenaRuleset rules) throws Exception {
        return ArenaRoom.restore(ArenaRoomCheckpointCodec.decode(Files.readAllBytes(path)), rules, 0);
    }
    private static void writeRoom(Path path, ArenaRoom room) throws Exception { Files.write(path, ArenaRoomCheckpointCodec.encode(room.checkpoint())); }
    private static UUID id(long value) { return new UUID(0, value); }
}
