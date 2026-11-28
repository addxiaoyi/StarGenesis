package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/** Measures staged mutations from a fixed checkpoint; no storage or server scheduling is included. */
public final class FactoryMutationProbe {
    private static volatile Object sink;
    private static final UUID ACTOR = new UUID(0, 1);

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("<checkpoint> <warmup> <iterations> <rounds>");
        byte[] encoded = Files.readAllBytes(Path.of(args[0]));
        FactoryCheckpoint checkpoint = FactoryCheckpointCodec.decode(encoded);
        FactorySession session = FactorySession.restore(checkpoint);
        int warmup = positive(args[1]), iterations = positive(args[2]), rounds = positive(args[3]);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        String[][] commands = {{"station", "queue", "factory:frame", "240000000", "1"},
                {"station", "cancel", "240000001"}, {"advance", "0", "1"}};
        System.out.printf(Locale.ROOT,
                "{\"java\":\"%s\",\"checkpoint_sha256\":\"%s\",\"orders\":%d,\"bids\":%d,"
                        + "\"production_actions\":%d,\"ledger_attempts\":%d,\"warmup\":%d,\"iterations\":%d,\"rounds\":%d}%n",
                System.getProperty("java.version"), hash(encoded), checkpoint.orders().size(),
                checkpoint.bidActions().size(), checkpoint.productionActions().size(),
                checkpoint.ledger().attempts().size(), warmup, iterations, rounds);
        for (String[] command : commands) {
            FactorySession.CommandResult result = session.command(ACTOR, command);
            byte[] staged = result.session().encode();
            if (!Arrays.equals(staged, FactoryCheckpointCodec.encode(FactoryCheckpointCodec.decode(staged))))
                throw new AssertionError("Noncanonical staged checkpoint");
            System.out.printf("{\"command\":\"%s\",\"staged_sha256\":\"%s\"}%n", String.join(" ", command), hash(staged));
            for (int i = 0; i < warmup; i++) consume(session, command);
        }
        for (int round = 0; round < rounds; round++) {
            for (String[] command : commands) {
                long allocation = memory.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                for (int i = 0; i < iterations; i++) consume(session, command);
                long elapsed = System.nanoTime() - start;
                long allocated = memory.getThreadAllocatedBytes(thread) - allocation;
                System.out.printf(Locale.ROOT,
                        "{\"command\":\"%s\",\"round\":%d,\"ns_per_op\":%.3f,\"bytes_per_op\":%.3f}%n",
                        String.join(" ", command), round, (double) elapsed / iterations, (double) allocated / iterations);
            }
        }
        if (!Arrays.equals(encoded, session.encode())) throw new AssertionError("Original session mutated");
    }

    private static void consume(FactorySession session, String[] command) {
        FactorySession.CommandResult result = session.command(ACTOR, command);
        if (!result.changed() || result.session() == session) throw new AssertionError("Mutation was not staged");
        sink = result.session().checkpoint();
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static int positive(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > 100_000) throw new IllegalArgumentException("Iteration count outside bounds");
        return parsed;
    }
}
