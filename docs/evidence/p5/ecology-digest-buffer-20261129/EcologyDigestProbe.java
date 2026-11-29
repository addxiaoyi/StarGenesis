package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.sim.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Public ecology operations against the packaged baseline/candidate, with exact checkpoint output. */
public final class EcologyDigestProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile Object sink;
    private static final UUID OWNER = new UUID(0, 123);
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "prepare" -> prepare(Path.of(args[1]));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]));
            case "measure" -> measure(Path.of(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            default -> throw new IllegalArgumentException("prepare INPUT | verify INPUT OUTPUT | measure INPUT WARMUP_MS SAMPLE_MS");
        }
    }
    private static void prepare(Path input) throws Exception {
        Files.createDirectory(input);
        EcologySession session = EcologySession.start(OWNER);
        write(input.resolve("personal-idle.checkpoint"), session.encodeCheckpoint(OWNER));
        for (int i = 0; i < 20; i++) session.step(OWNER);
        write(input.resolve("personal-history.checkpoint"), session.encodeCheckpoint(OWNER));
        for (int length : List.of(22, 23, 24)) save(input, "boundary-" + length,
                settings("b".repeat(length), 7, 12, 0, 100, 0, 0));
        save(input, "full-population", settings("full", Long.MIN_VALUE, 256, 1_000_000, 100_000, 10_000, 1000));
        var founders = new ArrayList<EcologyFounder>();
        for (int i = 0; i < 256; i++) founders.add(new EcologyFounder(new EcologyGenome(4, 1, 10000, 1), 100));
        var species = new ArrayList<MatterSpecies>(); var reactions = new ArrayList<MatterReaction>();
        Map<DesignId,Long> inventory = new TreeMap<>();
        for (int i = 0; i < 64; i++) {
            DesignId id = new DesignId("p".repeat(32) + ":s" + "x".repeat(91) + String.format(Locale.ROOT, "%03d", i));
            species.add(new MatterSpecies(id, 1)); inventory.put(id, 10000L);
        }
        for (int i = 0; i < 48; i++) {
            Map<DesignId,Integer> left = new TreeMap<>(), right = new TreeMap<>();
            for (int j = 0; j < 16; j++) { left.put(species.get(j).id(), 1); right.put(species.get(j + 16).id(), 1); }
            reactions.add(new MatterReaction(new DesignId("p".repeat(32) + ":r" + "y".repeat(91) + String.format(Locale.ROOT, "%03d", i)), left, right, 2));
        }
        save(input, "max-network", new EcologySettings("network", Long.MAX_VALUE, 256, 100000, 10000,
                256, 100000, 10000, 1000, founders, species, reactions, inventory));
        for (int i = 0; i < 12; i++) save(input, "seed-" + i,
                settings("seed-" + i, i % 2 == 0 ? i : -i, 1 + i * 2, i * 11, i * 3, i * 13, i * 83));
        try (var world = new EcologyWorld(new EcologySettings("extinct", 0, 1, 10, 0, 0, 10, 0, 0,
                List.of(new EcologyFounder(new EcologyGenome(1, 4, 20, 19), 0))))) {
            world.step(); write(input.resolve("extinct.checkpoint"), EcologyCheckpointCodec.encode(world.checkpoint()));
        }
        try (var world = new EcologyWorld(new EcologySettings("terminal", 1, 1, 1, 10, 0, 10, 0, 0,
                List.of(new EcologyFounder(new EcologyGenome(4, 1, 20, 1), 100))))) {
            world.step(); write(input.resolve("terminal.checkpoint"), EcologyCheckpointCodec.encode(world.checkpoint()));
        }
    }
    private static EcologySettings settings(String name, long seed, int founders, long nutrient, int energy, int input, int mutation) {
        var list = new ArrayList<EcologyFounder>();
        for (int i = 0; i < founders; i++) list.add(new EcologyFounder(new EcologyGenome(4, 1, 10000, 1), energy));
        return new EcologySettings(name, seed, 256, 100000, nutrient, 2, 100, input, mutation, list);
    }
    private static void save(Path input, String name, EcologySettings settings) throws Exception {
        try (var world = new EcologyWorld(settings)) { write(input.resolve(name + ".checkpoint"), EcologyCheckpointCodec.encode(world.checkpoint())); }
    }
    private static void verify(Path input, Path output) throws Exception {
        Files.createDirectory(output); var results = new TreeMap<String,Object>();
        List<Path> inputs;
        try (var files = Files.list(input)) { inputs = files.filter(p -> p.toString().endsWith(".checkpoint")).sorted().toList(); }
        for (Path file : inputs) {
            String name = file.getFileName().toString().replace(".checkpoint", "");
            byte[] original = Files.readAllBytes(file); EcologyCheckpoint checkpoint = EcologyCheckpointCodec.decode(original);
            try (var world = EcologyWorld.restore(checkpoint)) {
                if (!Arrays.equals(original, EcologyCheckpointCodec.encode(world.checkpoint()))) throw new AssertionError("Restoration changed bytes");
                capture(output, name + "-initial", world, results);
                for (int step = 1; step <= 8; step++) {
                    try {
                        EcologyStepResult result = world.step();
                        write(output.resolve(name + "-step-" + step + ".txt"), result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        capture(output, name + "-step-" + step, world, results);
                        if (result.terminal()) break;
                    } catch (IllegalStateException failure) {
                        results.put(name + "-step-" + step + "-rejection", Map.of("exception", failure.getClass().getName(), "message", failure.getMessage())); break;
                    }
                }
            }
            try (var world = EcologyWorld.restore(checkpoint)) {
                var before = world.snapshot();
                if (!before.organisms().isEmpty() && before.tick() < checkpoint.settings().maxSteps()) {
                    long id = before.organisms().getFirst().id();
                    for (int trait = 0; trait < 4; trait++) {
                        world.editGenome(id, trait, trait % 2 == 0 ? -1 : 1);
                        capture(output, name + "-gene-" + trait, world, results);
                    }
                }
                if (!checkpoint.settings().matterReactions().isEmpty() && before.tick() < checkpoint.settings().maxSteps()) {
                    MatterReaction reaction = checkpoint.settings().matterReactions().getFirst();
                    world.removeReaction(reaction.id()); capture(output, name + "-remove-reaction", world, results);
                    world.addReaction(reaction); capture(output, name + "-restore-reaction", world, results);
                }
            }
        }
        write(output.resolve("results.json"), JSON.writeValueAsBytes(results));
        System.out.println(JSON.writeValueAsString(Map.of("inputs", inputs.size(), "outcomes", results.size())));
    }
    private static void capture(Path output, String name, EcologyWorld world, Map<String,Object> results) throws Exception {
        var snapshot = world.snapshot(); String hash = world.stateHash();
        if (!hash.equals(snapshot.stateHash()) || !world.snapshot().equals(snapshot)) throw new AssertionError("Query changed state");
        byte[] bytes = EcologyCheckpointCodec.encode(world.checkpoint());
        if (!EcologyCheckpointCodec.decode(bytes).snapshot().equals(snapshot)) throw new AssertionError("Checkpoint changed snapshot");
        write(output.resolve(name + ".checkpoint"), bytes);
        results.put(name, Map.of("sha256", sha(bytes), "state_hash", hash, "tick", snapshot.tick(), "population", snapshot.organisms().size()));
    }
    private static void measure(Path input, int warmupMs, int sampleMs) throws Exception {
        if (warmupMs < 100 || warmupMs > 10000 || sampleMs < 100 || sampleMs > 10000) throw new IllegalArgumentException("Duration");
        byte[] encoded = Files.readAllBytes(input); EcologyCheckpoint checkpoint = EcologyCheckpointCodec.decode(encoded);
        try (var world = EcologyWorld.restore(checkpoint)) {
            var operations = new LinkedHashMap<String,Runnable>();
            operations.put("stateHash", () -> sink = world.stateHash());
            operations.put("restore", () -> { try (var restored = EcologyWorld.restore(checkpoint)) { sink = restored; } });
            operations.put("restoreStepCheckpoint", () -> {
                try (var restored = EcologyWorld.restore(checkpoint)) { restored.step(); sink = EcologyCheckpointCodec.encode(restored.checkpoint()); }
            });
            if (input.getFileName().toString().startsWith("personal-")) {
                operations.put("personalResumeStepSave", () -> {
                    EcologySession restored = EcologySession.resume(OWNER, encoded);
                    restored.step(OWNER); sink = restored.encodeCheckpoint(OWNER);
                });
            }
            ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters required");
            memory.setThreadAllocatedMemoryEnabled(true); long thread = Thread.currentThread().threadId();
            System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"), "input", input.getFileName().toString(),
                    "input_sha256", sha(encoded), "state_hash", world.stateHash(), "warmup_ms", warmupMs, "sample_ms", sampleMs, "rounds", 5)));
            for (var entry : operations.entrySet()) {
                Runnable operation = entry.getValue(); int warm = 0; long deadline = System.nanoTime() + warmupMs * 1_000_000L;
                do { operation.run(); warm++; } while (warm < 300 || System.nanoTime() < deadline);
                for (int round = 0; round < 5; round++) {
                    long before = memory.getThreadAllocatedBytes(thread), start = System.nanoTime(); int count = 0;
                    do { operation.run(); count++; } while (count < 50 || System.nanoTime() - start < sampleMs * 1_000_000L);
                    long elapsed = System.nanoTime() - start, allocated = memory.getThreadAllocatedBytes(thread) - before;
                    System.out.println(JSON.writeValueAsString(Map.of("operation", entry.getKey(), "round", round, "warmup_iterations", warm,
                            "iterations", count, "elapsed_ns", elapsed, "allocated_bytes", allocated,
                            "ns_per_op", (double) elapsed / count, "bytes_per_op", (double) allocated / count)));
                }
            }
            if (!Arrays.equals(encoded, EcologyCheckpointCodec.encode(world.checkpoint()))) throw new AssertionError("Measurement changed baseline");
        }
    }
    private static void write(Path path, byte[] bytes) throws Exception { Files.write(path, bytes, StandardOpenOption.CREATE_NEW); }
    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
