import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.SerializationFeature;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;

/** Compile once against the baseline shaded plugin; run unchanged against both artifacts. */
public final class BlueprintGraphProbe {
    private static final UUID OWNER = new UUID(0, 71);
    private static final ModuleCatalog CATALOG = ModuleCatalog.standard();
    private static final BlueprintBudget BUDGET = new BlueprintBudget(128, 256, 1_000_000, 1_000_000);
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static volatile Object sink;
    private final DesignCodec codec = new DesignCodec();
    private final BlueprintAnalyzer analyzer = new BlueprintAnalyzer(CATALOG, BUDGET);

    public static void main(String[] args) throws Exception {
        var probe = new BlueprintGraphProbe();
        switch (args[0]) {
            case "verify" -> probe.verify(Path.of(args[1]));
            case "measure" -> probe.measure(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            default -> throw new IllegalArgumentException("verify OUTPUT | measure CASE WARMUP_MS SAMPLE_MS");
        }
    }

    private void verify(Path output) throws Exception {
        Files.createDirectory(output);
        Map<String, Object> results = new TreeMap<>();
        for (int count : new int[] {1, 2, 8, 32, 128}) {
            for (boolean dense : new boolean[] {false, true}) {
                if (count < 3 && dense) continue;
                for (boolean reversed : new boolean[] {false, true}) {
                    String name = count + (dense ? "-dense" : "-chain") + (reversed ? "-reversed" : "-forward");
                    Blueprint blueprint = fixture(count, dense, reversed);
                    String source = codec.writeEdited(blueprint, OWNER);
                    write(output.resolve(name + "-source.json"), source.getBytes(StandardCharsets.UTF_8));
                    blueprint = (Blueprint) codec.load(source);
                    var editor = BlueprintEditorSession.edit(OWNER, blueprint, CATALOG, BUDGET);
                    String target = "node_" + (count - 1);
                    editor.rotate(target);
                    BlueprintPreview preview = editor.preview();
                    require(preview.canSave(), "valid fixture " + name);
                    byte[] checkpoint = editor.encodeCheckpoint(codec);
                    write(output.resolve(name + "-initial.checkpoint"), checkpoint);
                    var restored = BlueprintEditorSession.restoreCheckpoint(OWNER, checkpoint, codec, CATALOG, BUDGET);
                    require(Arrays.equals(checkpoint, restored.encodeCheckpoint(codec)), "stable checkpoint");
                    var result = new TreeMap<String, Object>();
                    result.put("analysis", analyzer.analyze(blueprint));
                    result.put("preview", preview);
                    result.put("unauthorizedRestore", rejection(() -> BlueprintEditorSession.restoreCheckpoint(
                            new UUID(0, 72), checkpoint, codec, CATALOG, BUDGET)));
                    if (!dense && count > 1) {
                        result.put("disconnectedEdit", rejection(() -> restored.disconnect("node_0", "node_1")));
                        require(Arrays.equals(checkpoint, restored.encodeCheckpoint(codec)), "atomic rejected edit");
                    }
                    restored.rotate(target);
                    restored.preview();
                    write(output.resolve(name + "-edited.checkpoint"), restored.encodeCheckpoint(codec));
                    require(restored.undo(), "undo change");
                    restored.preview();
                    write(output.resolve(name + "-undone.checkpoint"), restored.encodeCheckpoint(codec));
                    String saved = restored.save(codec);
                    require(saved.equals(codec.write(codec.load(saved))), "canonical saved design");
                    require(!restored.hasUnsavedChanges() && !restored.canUndo(), "save resets history");
                    write(output.resolve(name + "-saved.json"), saved.getBytes(StandardCharsets.UTF_8));
                    results.put(name, result);
                }
            }
        }
        write(output.resolve("results.json"), JSON.writeValueAsBytes(results));
        System.out.println("Verified " + results.size() + " blueprint lifecycles");
    }

    private void measure(String name, int warmupMs, int sampleMs) throws Exception {
        if (warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid duration");
        Blueprint input = switch (name) {
            case "single" -> fixture(1, false, false);
            case "typical-32-64" -> fixture(32, true, true);
            case "limit-128-256" -> fixture(128, true, true);
            case "reverse-chain-128" -> fixture(128, false, true);
            default -> throw new IllegalArgumentException("Unknown benchmark case");
        };
        String source = codec.writeEdited(input, OWNER);
        Blueprint blueprint = (Blueprint) codec.load(source);
        String target = "node_" + (blueprint.components().size() - 1);
        var editor = BlueprintEditorSession.edit(OWNER, blueprint, CATALOG, BUDGET);
        editor.rotate(target); editor.preview();
        byte[] checkpoint = editor.encodeCheckpoint(codec);
        var operations = new LinkedHashMap<String, Runnable>();
        operations.put("construct", () -> sink = new Blueprint(blueprint.metadata(), blueprint.components(), blueprint.connections()));
        operations.put("analyze", () -> sink = analyzer.analyze(blueprint));
        operations.put("restoreRotatePreviewCheckpoint", () -> {
            var restored = BlueprintEditorSession.restoreCheckpoint(OWNER, checkpoint, codec, CATALOG, BUDGET);
            restored.rotate(target); restored.preview();
            sink = restored.encodeCheckpoint(codec);
        });
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"), "case", name,
                "components", blueprint.components().size(), "connections", blueprint.connections().size(),
                "source_sha256", hash(source.getBytes(StandardCharsets.UTF_8)), "checkpoint_sha256", hash(checkpoint),
                "warmup_ms", warmupMs, "sample_ms", sampleMs, "samples", 5)));
        for (var entry : operations.entrySet()) {
            Runnable operation = entry.getValue();
            long start = System.nanoTime(); int warmed = 0;
            do { operation.run(); warmed++; } while (warmed < 128 || System.nanoTime() - start < warmupMs * 1_000_000L);
            for (int sample = 0; sample < 5; sample++) {
                long before = memory.getThreadAllocatedBytes(thread);
                start = System.nanoTime(); int iterations = 0;
                do { operation.run(); iterations++; }
                while (iterations < 64 || System.nanoTime() - start < sampleMs * 1_000_000L);
                long elapsed = System.nanoTime() - start;
                long allocated = memory.getThreadAllocatedBytes(thread) - before;
                System.out.println(JSON.writeValueAsString(Map.of("operation", entry.getKey(), "sample", sample,
                        "warmup_iterations", warmed, "iterations", iterations, "elapsed_ns", elapsed,
                        "allocated_bytes", allocated, "ns_per_op", (double) elapsed / iterations,
                        "bytes_per_op", (double) allocated / iterations)));
            }
        }
    }

    private static Blueprint fixture(int count, boolean dense, boolean reversed) {
        var metadata = new DesignMetadata(new DesignId("probe:blueprint_graph"), 1, "1.0.0", OWNER,
                "graph-界-🚀", List.of(), "", new DesignPermissions(true, true, Set.of(new UUID(0, 73))));
        var components = new ArrayList<Blueprint.Component>();
        for (int index = 0; index < count; index++) {
            int row = index / 16, column = index % 16;
            components.add(new Blueprint.Component("node_" + index, index == 0 ? ModuleCatalog.CORE_TYPE : "genesis:frame",
                    row % 2 == 0 ? column : 15 - column, 0, row, 0));
        }
        int edgeCount = dense ? Math.min(Math.min(256, count * 2), count * (count - 1) / 2) : count - 1;
        var edges = new ArrayList<Blueprint.Connection>();
        for (int offset = 1; offset < count && edges.size() < edgeCount; offset++) {
            for (int index = offset; index < count && edges.size() < edgeCount; index++)
                edges.add(new Blueprint.Connection("node_" + (index - offset), "node_" + index));
        }
        if (reversed) {
            Collections.reverse(edges);
            edges.replaceAll(edge -> new Blueprint.Connection(edge.to(), edge.from()));
        }
        // Keep the first component at one end of the reverse-ordered chain: the baseline must traverse all passes.
        return new Blueprint(metadata, components, edges);
    }

    private static String rejection(Runnable operation) {
        try { operation.run(); throw new AssertionError("Expected rejection"); }
        catch (IllegalArgumentException | SecurityException expected) {
            return expected.getClass().getName() + ": " + expected.getMessage();
        }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void write(Path path, byte[] bytes) throws Exception {
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW);
    }
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
