package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.sim.EcologyWorld;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Packaged-plugin parity and allocation probe; filesystem setup is outside query measurements. */
public final class SharedEcologyQueryProbe {
    private static final UUID GROUP = new UUID(0, 601), OWNER = new UUID(0, 602), MEMBER = new UUID(0, 603);
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("prepare")) {
            Path directory = Path.of(args[1]);
            Files.createDirectories(directory);
            try (EcologyWorld world = new EcologyWorld(EcologySession.sharedSettings(GROUP))) {
                Files.write(directory.resolve("starter.eco"), encode(world));
                for (int tick = 0; tick < 20; tick++) world.step();
                Files.write(directory.resolve("history.eco"), encode(world));
            }
            return;
        }
        if (args.length == 3 && args[0].equals("verify")) {
            verify(Path.of(args[1]), Path.of(args[2]));
            return;
        }
        if (args.length != 6 || !args[0].equals("measure"))
            throw new IllegalArgumentException("prepare DIR | verify INPUT DIR | measure INPUT DIR WARMUP ITERATIONS ROUNDS");
        Path input = Path.of(args[1]), directory = Path.of(args[2]);
        int warmup = positive(args[3]), iterations = positive(args[4]), rounds = positive(args[5]);
        SharedEcologyCommands commands = load(input, directory);
        String[] query = {"status", GROUP.toString()};
        String expected = commands.execute(OWNER, query);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        var snapshot = commands.groupsFor(OWNER).getFirst().checkpoint().snapshot();
        System.out.printf(Locale.ROOT, "{\"java\":\"%s\",\"input_sha256\":\"%s\",\"tick\":%d,\"population\":%d,\"state_hash\":\"%s\"}%n",
                System.getProperty("java.version"), sha(Files.readAllBytes(input)), snapshot.tick(),
                snapshot.statistics().population(), snapshot.stateHash());
        for (int i = 0; i < warmup; i++) sink = commands.execute(OWNER, query);
        for (int round = 0; round < rounds; round++) {
            long allocated = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
            for (int i = 0; i < iterations; i++) sink = commands.execute(OWNER, query);
            long elapsed = System.nanoTime() - start;
            allocated = memory.getThreadAllocatedBytes(thread) - allocated;
            if (!expected.equals(sink)) throw new AssertionError("Query changed response");
            System.out.printf(Locale.ROOT, "{\"round\":%d,\"iterations\":%d,\"ns_per_op\":%.3f,\"bytes_per_op\":%.3f}%n",
                    round, iterations, (double) elapsed / iterations, (double) allocated / iterations);
        }
        if (!Arrays.equals(Files.readAllBytes(input), Files.readAllBytes(groupPath(directory))))
            throw new AssertionError("Query changed stored state");
    }

    private static byte[] encode(EcologyWorld world) {
        return EcologyGroupCodec.encode(new EcologyGroupRecord(GROUP, OWNER, List.of(OWNER, MEMBER), world.checkpoint()));
    }

    private static SharedEcologyCommands load(Path input, Path directory) throws Exception {
        Files.createDirectories(groupPath(directory).getParent());
        Files.copy(input, groupPath(directory));
        return new SharedEcologyCommands(directory);
    }

    private static void verify(Path input, Path directory) throws Exception {
        SharedEcologyCommands commands = load(input, directory.resolve("data"));
        StringBuilder trace = new StringBuilder();
        record(commands, directory, trace, "initial");
        long tick = commands.groupsFor(OWNER).getFirst().checkpoint().snapshot().tick();
        trace.append(commands.execute(MEMBER, new String[] {"step", GROUP.toString(), Long.toString(tick)})).append('\n');
        record(commands, directory, trace, "stepped");
        try {
            commands.execute(OWNER, new String[] {"step", GROUP.toString(), Long.toString(tick)});
            throw new AssertionError("Stale step succeeded");
        } catch (IllegalArgumentException expected) { trace.append(expected.getMessage()).append('\n'); }
        commands.execute(OWNER, new String[] {"remove", GROUP.toString(), MEMBER.toString()});
        record(commands, directory, trace, "removed");
        try {
            commands.execute(MEMBER, new String[] {"status", GROUP.toString()});
            throw new AssertionError("Removed member queried state");
        } catch (SecurityException expected) { trace.append(expected.getMessage()).append('\n'); }
        commands.execute(OWNER, new String[] {"add", GROUP.toString(), MEMBER.toString()});
        record(commands, directory, trace, "rejoined");
        SharedEcologyCommands restarted = new SharedEcologyCommands(directory.resolve("data"));
        record(restarted, directory, trace, "restarted");
        Files.writeString(directory.resolve("trace.log"), trace);
    }

    private static void record(SharedEcologyCommands commands, Path directory, StringBuilder trace, String name) throws Exception {
        trace.append(commands.execute(OWNER, new String[] {"status", GROUP.toString()})).append('\n');
        var group = commands.groupsFor(OWNER).getFirst();
        Files.write(directory.resolve(name + ".eco"), EcologyGroupCodec.encode(group));
        Files.writeString(directory.resolve(name + ".snapshot"), group.checkpoint().snapshot().toString());
    }

    private static Path groupPath(Path directory) { return directory.resolve("ecology-groups").resolve(GROUP + ".eco"); }
    private static int positive(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > 100_000) throw new IllegalArgumentException("Iteration count outside bounds");
        return parsed;
    }
    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
