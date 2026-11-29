package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.sim.*;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Run the same recovery checks and bounded query measurements against baseline/candidate plugin JARs. */
public final class EcologyLifecycleProbe {
    private static final UUID OWNER = new UUID(0, 123);
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("prepare")) {
            Path directory = Path.of(args[1]); Files.createDirectories(directory);
            EcologySession session = EcologySession.start(OWNER);
            Files.write(directory.resolve("idle.checkpoint"), session.encodeCheckpoint(OWNER));
            for (int i = 0; i < 20; i++) session.step(OWNER);
            Files.write(directory.resolve("history.checkpoint"), session.encodeCheckpoint(OWNER));
            return;
        }
        if (args.length == 2 && args[0].equals("lifecycle")) { lifecycle(Path.of(args[1])); return; }
        if (args.length != 4 && args.length != 5)
            throw new IllegalArgumentException("prepare|lifecycle DIR or CHECKPOINT WARMUP ITERATIONS ROUNDS [OPERATION]");
        byte[] encoded = Files.readAllBytes(Path.of(args[0]));
        EcologySession session = EcologySession.resume(OWNER, encoded);
        int warmup = positive(args[1]), iterations = positive(args[2]), rounds = positive(args[3]);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.printf(Locale.ROOT, "{\"java\":\"%s\",\"input_sha256\":\"%s\",\"tick\":%d,\"population\":%d,\"state_hash\":\"%s\"}%n",
                System.getProperty("java.version"), sha(encoded), session.snapshot(OWNER).tick(),
                session.snapshot(OWNER).statistics().population(), session.snapshot(OWNER).stateHash());
        for (String operation : args.length == 5 ? List.of(args[4]) : List.of("snapshot", "resume", "step")) {
            int multiplier = operation.equals("snapshot") ? 10 : 1;
            for (int i = 0; i < warmup * multiplier; i++) consume(operation, session, encoded);
            for (int round = 0; round < rounds; round++) {
                int count = iterations * multiplier;
                long allocated = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
                for (int i = 0; i < count; i++) consume(operation, session, encoded);
                long elapsed = System.nanoTime() - start;
                allocated = memory.getThreadAllocatedBytes(thread) - allocated;
                System.out.printf(Locale.ROOT, "{\"operation\":\"%s\",\"round\":%d,\"iterations\":%d,\"ns_per_op\":%.3f,\"bytes_per_op\":%.3f}%n",
                        operation, round, count, (double) elapsed / count, (double) allocated / count);
            }
        }
        if (!Arrays.equals(encoded, session.encodeCheckpoint(OWNER))) throw new AssertionError("Query changed state");
        EcologySession first = EcologySession.resume(OWNER, encoded), second = EcologySession.resume(OWNER, encoded);
        if (!first.step(OWNER).equals(second.step(OWNER))) throw new AssertionError("Resume diverged");
        System.out.printf("{\"next_checkpoint_sha256\":\"%s\"}%n", sha(first.encodeCheckpoint(OWNER)));
    }

    private static void consume(String operation, EcologySession session, byte[] encoded) {
        sink = switch (operation) {
            case "snapshot" -> session.snapshot(OWNER);
            case "resume" -> EcologySession.resume(OWNER, encoded);
            case "step" -> EcologySession.resume(OWNER, encoded).step(OWNER);
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static void lifecycle(Path directory) throws Exception {
        Files.createDirectories(directory);
        var genome = new EcologyGenome(1, 4, 20, 19);
        var settings = new EcologySettings("declining", 19, 3, 10, 0, 0, 100, 0, 0,
                List.of(new EcologyFounder(genome, 0), new EcologyFounder(genome, 4), new EcologyFounder(genome, 8)));
        try (EcologyWorld world = new EcologyWorld(settings)) {
            for (int tick = 0; tick <= 3; tick++) {
                if (tick > 0) Files.writeString(directory.resolve("step-" + tick + ".txt"), world.step().toString());
                Files.writeString(directory.resolve("snapshot-" + tick + ".txt"), world.snapshot().toString());
                try {
                    byte[] checkpoint = EcologyCheckpointCodec.encode(world.checkpoint());
                    var restored = EcologyCheckpointCodec.decode(checkpoint);
                    if (!restored.equals(world.checkpoint())) throw new AssertionError("Roundtrip differs");
                    Files.write(directory.resolve("tick-" + tick + ".checkpoint"), checkpoint);
                    System.out.printf("{\"tick\":%d,\"saved\":true,\"sha256\":\"%s\"}%n", tick, sha(checkpoint));
                } catch (IllegalArgumentException failure) {
                    System.out.printf("{\"tick\":%d,\"saved\":false,\"error\":\"%s\"}%n", tick, failure.getMessage());
                }
            }
        }
    }

    private static int positive(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > 10000) throw new IllegalArgumentException("Iteration count outside bounds");
        return parsed;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
