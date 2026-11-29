package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;
import dev.stargenesis.sim.FactorySettings;
import dev.stargenesis.sim.FactoryWorld;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Bounded query microbenchmark. Run unchanged against both plugin artifacts in separate JVMs. */
public final class FactoryQueryProbe {
    private static volatile Object sink;
    private static final List<UUID> MEMBERS = List.of(1, 2, 3, 4).stream()
            .map(index -> new UUID(0, index)).toList();

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("prepare")) {
            prepare(Path.of(args[1]));
            return;
        }
        if (args.length != 4) throw new IllegalArgumentException("<checkpoint> <warmup> <iterations> <rounds>");
        byte[] encoded = Files.readAllBytes(Path.of(args[0]));
        FactoryCheckpoint checkpoint = FactoryCheckpointCodec.decode(encoded);
        FactorySession session = FactorySession.restore(checkpoint);
        int warmup = positive(args[1]), iterations = positive(args[2]), rounds = positive(args[3]);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        String[][] commands = {{"status"}, {"station", "status"}, {"orders"}};
        System.out.printf(Locale.ROOT,
                "{\"java\":\"%s\",\"checkpoint_sha256\":\"%s\",\"orders\":%d,\"bids\":%d,"
                + "\"production_actions\":%d,\"ledger_attempts\":%d,\"station_jobs\":%d,\"warmup\":%d,\"iterations\":%d,\"rounds\":%d}%n",
                System.getProperty("java.version"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded)),
                checkpoint.orders().size(), checkpoint.bidActions().size(), checkpoint.productionActions().size(),
                checkpoint.ledger().attempts().size(), checkpoint.stationJobs().size(), warmup, iterations, rounds);
        for (String[] command : commands) {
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
        if (!java.util.Arrays.equals(encoded, session.encode()))
            throw new AssertionError("Queries changed the checkpoint bytes");
    }

    private static void consume(FactorySession session, String[] command) {
        FactorySession.CommandResult result = session.command(MEMBERS.getFirst(), command);
        if (result.changed() || result.session() != session) throw new AssertionError("Query mutated state");
        sink = result.message();
    }

    private static int positive(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > 100_000) throw new IllegalArgumentException("Iteration count outside bounds");
        return parsed;
    }

    private static void prepare(Path directory) throws Exception {
        Files.createDirectories(directory);
        FactorySession initial = FactorySession.start(MEMBERS);
        Files.write(directory.resolve("idle.checkpoint"), initial.encode());
        try (FactoryWorld world = FactoryWorld.restore(initial.checkpoint())) {
            List<AgentId> members = initial.checkpoint().settings().members();
            for (int i = 0; i < FactorySettings.MAX_ORDERS; i++) {
                DesignId order = new DesignId(String.format(Locale.ROOT, "factory:probe-%02d", i));
                world.createOrder(members.getFirst(), order, 1, 1, 100, 100);
                for (AgentId member : members) world.placeBid(member, order, i, 1);
            }
            for (int i = 0; i < 256; i++) {
                AgentId member = members.get(i % members.size());
                world.queueProduction(member, 1_000 + i * 2, new DesignId("factory:frame"), 1);
                world.cancelProduction(member, 1_001 + i * 2);
            }
            for (AgentId member : members)
                world.queueProduction(member, 2_000, new DesignId("factory:plate"), 1);
            Files.write(directory.resolve("history.checkpoint"), FactoryCheckpointCodec.encode(world.checkpoint()));
        }
    }
}
