import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.node.ObjectNode;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Standalone probe of packaged plugins; no server or production fixture hooks required. */
public final class DesignCodecAllocationProbe {
    private static volatile Object sink;
    private final DesignCodec codec = new DesignCodec();
    private final ObjectMapper json = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        var probe = new DesignCodecAllocationProbe();
        switch (args[0]) {
            case "prepare" -> probe.prepare(Path.of(args[1]));
            case "verify" -> probe.verify(Path.of(args[1]), Path.of(args[2]));
            case "measure" -> probe.measure(Path.of(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            default -> throw new IllegalArgumentException("prepare DIR | verify INPUT OUTPUT | measure INPUT WARMUP_MS SAMPLE_MS");
        }
    }

    private void prepare(Path directory) throws Exception {
        Files.createDirectory(directory);
        for (String name : List.of("blueprint", "program", "protocol", "contract", "arena_ruleset", "arena_ruleset-v2")) {
            try (var stream = DesignCodec.class.getResourceAsStream("/examples/" + name + ".json")) {
                if (stream == null) throw new AssertionError(name);
                write(directory.resolve(name + ".json"), codec.write(codec.load(new String(stream.readAllBytes(), StandardCharsets.UTF_8))));
            }
        }
        UUID owner = new UUID(0, 1);
        var editors = new HashSet<UUID>();
        for (int i = 2; i < 66; i++) editors.add(new UUID(0, i));
        var metadata = new DesignMetadata(new DesignId("probe:codec"), 1, "1.0.0", owner,
                "codec-界-🚀", List.of(), "", new DesignPermissions(true, true, editors));
        var nodes = new ArrayList<Program.Node>();
        for (int i = 0; i < 64; i++) nodes.add(new Program.Node("node_" + i, Program.Operation.CONSTANT,
                Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", Integer.toString(i))));
        write(directory.resolve("program-64.json"), codec.writeEdited(new Program(metadata, nodes, List.of(), 64), owner));
    }

    private void verify(Path input, Path output) throws Exception {
        Files.createDirectory(output);
        var results = new TreeMap<String, Object>();
        var cases = json.readTree(Files.readString(input.resolve("cases.json")));
        for (var test : cases) {
            String name = test.path("name").asText(), method = test.path("method").asText();
            String source = Files.readString(input.resolve(test.path("file").asText()));
            var result = new TreeMap<String, Object>();
            String encoded = null;
            try {
                switch (method) {
                    case "load" -> encoded = codec.write(codec.load(source));
                    case "seal" -> encoded = codec.seal(source);
                    case "edit", "unauthorized" -> {
                        var document = codec.load(source);
                        UUID actor = method.equals("unauthorized") ? new UUID(-1, -1) : document.metadata().author();
                        encoded = codec.writeEdited(document, actor);
                    }
                    case "stale" -> {
                        var document = (Program) codec.load(source);
                        encoded = codec.write(new Program(document.metadata(), document.nodes(), document.edges(),
                                document.maxInstructionsPerStep() + 1));
                    }
                    case "migrate-v0" -> encoded = codec.migrateV0(source).json();
                    case "migrate-arena" -> encoded = codec.migrateArenaV1(source).json();
                    default -> throw new AssertionError(method);
                }
                // Every successful operation must remain loadable and canonical on a subsequent write.
                if (!encoded.equals(codec.write(codec.load(encoded)))) throw new AssertionError("Unstable bytes: " + name);
                result.put("accepted", true);
            } catch (IllegalArgumentException | SecurityException expected) {
                result.put("accepted", false);
                result.put("exception", expected.getClass().getName());
                result.put("message", expected.getMessage());
            }
            if (!Objects.equals(result.get("accepted"), test.path("accepted").asBoolean()))
                throw new AssertionError("Unexpected outcome " + name + ": " + result);
            if (Boolean.TRUE.equals(result.get("accepted"))) {
                write(output.resolve(name + ".json"), encoded);
                result.put("sha256", hash(encoded.getBytes(StandardCharsets.UTF_8)));
            }
            results.put(name, result);
        }
        write(output.resolve("results.json"), json.writeValueAsString(results));
        System.out.println("Verified " + results.size() + " cases");
    }

    private void measure(Path input, int warmupMs, int sampleMs) throws Exception {
        if (warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid duration");
        byte[] bytes = Files.readAllBytes(input);
        String sealed = new String(bytes, StandardCharsets.UTF_8);
        DesignDocument document = codec.load(sealed);
        ObjectNode root = (ObjectNode) json.readTree(sealed);
        ((ObjectNode) root.path("metadata")).put("hash", "");
        String unsigned = root.toString();
        var operations = new LinkedHashMap<String, Runnable>();
        operations.put("load", () -> sink = codec.load(sealed));
        operations.put("seal", () -> sink = codec.seal(unsigned));
        operations.put("write", () -> sink = codec.write(document));
        operations.put("writeEdited", () -> sink = codec.writeEdited(document, document.metadata().author()));
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(json.writeValueAsString(Map.of("java", System.getProperty("java.version"),
                "input", input.getFileName().toString(), "input_sha256", hash(bytes), "bytes", bytes.length,
                "warmup_ms", warmupMs, "sample_ms", sampleMs, "rounds", 5)));
        for (var entry : operations.entrySet()) {
            Runnable operation = entry.getValue();
            long deadline = System.nanoTime() + warmupMs * 1_000_000L;
            int warmed = 0;
            do { operation.run(); warmed++; } while (warmed < 500 || System.nanoTime() < deadline);
            for (int round = 0; round < 5; round++) {
                long before = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
                int iterations = 0;
                do { operation.run(); iterations++; }
                while (iterations < 100 || System.nanoTime() - start < sampleMs * 1_000_000L);
                long elapsed = System.nanoTime() - start;
                long allocated = memory.getThreadAllocatedBytes(thread) - before;
                System.out.println(json.writeValueAsString(Map.of("operation", entry.getKey(), "round", round,
                        "warmup_iterations", warmed, "iterations", iterations, "elapsed_ns", elapsed,
                        "allocated_bytes", allocated, "ns_per_op", (double) elapsed / iterations,
                        "bytes_per_op", (double) allocated / iterations)));
            }
        }
    }

    private static void write(Path path, String value) throws Exception {
        Files.writeString(path, value, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
