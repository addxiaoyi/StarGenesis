import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.SerializationFeature;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Compile once against a baseline shaded plugin, then compare complete graph/editor behavior. */
public final class ProgramGraphProbe {
    private static final UUID OWNER = new UUID(0, 81);
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static volatile Object sink;
    private final DesignCodec codec = new DesignCodec();

    public static void main(String[] args) throws Exception {
        var probe = new ProgramGraphProbe();
        switch (args[0]) {
            case "verify" -> probe.verify(Path.of(args[1]));
            case "measure" -> probe.measure(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            default -> throw new IllegalArgumentException("verify OUTPUT | measure CASE WARMUP_MS SAMPLE_MS");
        }
    }

    private void verify(Path output) throws Exception {
        Files.createDirectory(output);
        Map<String, Object> results = new TreeMap<>();
        for (String name : List.of("constant-1", "chain-2", "fanin-8", "constant-64", "chain-64", "fanin-64", "chain-256", "fanin-256")) {
            for (boolean reversed : new boolean[] {false, true}) {
                String key = name + (reversed ? "-reversed" : "-forward");
                Program source = fixture(name, reversed);
                String encoded = codec.writeEdited(source, OWNER);
                write(output.resolve(key + "-source.json"), encoded.getBytes(StandardCharsets.UTF_8));
                source = (Program) codec.load(encoded);
                var editor = ProgramEditorSession.edit(OWNER, source);
                editor.updateParameters("node_0", Map.of("value", "11"));
                var preview = editor.preview();
                byte[] initial = editor.encodeCheckpoint(codec);
                write(output.resolve(key + "-initial.checkpoint"), initial);
                var restored = ProgramEditorSession.resume(OWNER, initial, codec);
                require(Arrays.equals(initial, restored.encodeCheckpoint(codec)), "stable checkpoint");
                Map<String, Object> result = new TreeMap<>();
                TypedProgram compiled = new ProgramCompiler().compile(source);
                result.put("compiled", compiled);
                result.put("execution", execute(compiled));
                result.put("preview", preview);
                result.put("unauthorizedRestore", rejection(() -> ProgramEditorSession.resume(new UUID(0, 82), initial, codec)));
                if (!name.startsWith("constant-")) {
                    String target = "node_" + (source.nodes().size() - 1);
                    List<String> inputs = name.startsWith("fanin-") ? List.of(target, "node_0") : List.of(target);
                    result.put("cyclicEdit", rejection(() -> restored.replaceInputs(target, inputs)));
                    require(Arrays.equals(initial, restored.encodeCheckpoint(codec)), "atomic rejected cycle");
                }
                restored.updateParameters("node_0", Map.of("value", "13")); restored.preview();
                write(output.resolve(key + "-edited.checkpoint"), restored.encodeCheckpoint(codec));
                require(restored.undo(), "undo changed constant"); restored.preview();
                byte[] undone = restored.encodeCheckpoint(codec);
                require(Arrays.equals(initial, undone), "undo restores initial checkpoint");
                write(output.resolve(key + "-undone.checkpoint"), undone);
                String saved = restored.save(codec);
                require(saved.equals(codec.write(codec.load(saved))), "canonical saved design");
                require(!restored.hasUnsavedChanges() && !restored.canUndo(), "save resets history");
                write(output.resolve(key + "-saved.json"), saved.getBytes(StandardCharsets.UTF_8));
                result.put("savedExecution", execute(new ProgramCompiler().compile((Program) codec.load(saved))));
                results.put(key, result);
            }
        }
        write(output.resolve("results.json"), JSON.writeValueAsBytes(results));
        System.out.println("Verified " + results.size() + " program graph/editor lifecycles");
    }

    private void measure(String name, int warmupMs, int sampleMs) throws Exception {
        if (warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid duration");
        Program source = fixture(name, true);
        String encoded = codec.writeEdited(source, OWNER);
        Program program = (Program) codec.load(encoded);
        var editor = ProgramEditorSession.edit(OWNER, program);
        editor.updateParameters("node_0", Map.of("value", "11")); editor.preview();
        byte[] checkpoint = editor.encodeCheckpoint(codec);
        var operations = new LinkedHashMap<String, Runnable>();
        operations.put("construct", () -> sink = new Program(program.metadata(), program.nodes(), program.edges(), program.maxInstructionsPerStep()));
        operations.put("freshLoad", () -> sink = new DesignCodec().load(encoded));
        operations.put("restoreChangePreviewCheckpoint", () -> {
            var restored = ProgramEditorSession.resume(OWNER, checkpoint, codec);
            restored.updateParameters("node_0", Map.of("value", "13")); restored.preview();
            sink = restored.encodeCheckpoint(codec);
        });
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"), "case", name,
                "nodes", program.nodes().size(), "edges", program.edges().size(),
                "source_sha256", hash(encoded.getBytes(StandardCharsets.UTF_8)), "checkpoint_sha256", hash(checkpoint),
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

    private static Program fixture(String name, boolean reversed) {
        String[] parts = name.split("-"); int count = Integer.parseInt(parts[1]);
        if (!Set.of("constant", "chain", "fanin").contains(parts[0]) || count < 1 || count > 256
                || parts[0].equals("fanin") && count < 2) throw new IllegalArgumentException("Unknown fixture");
        var metadata = new DesignMetadata(new DesignId("probe:program_graph"), 1, "1.0.0", OWNER,
                "graph-界-🚀", List.of(), "", new DesignPermissions(false, false, Set.of()));
        List<Program.Node> nodes = new ArrayList<>(); List<Program.Edge> edges = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            boolean constant = parts[0].equals("constant") || i == 0 || parts[0].equals("fanin") && i == 1;
            Program.Operation operation = constant ? Program.Operation.CONSTANT
                    : parts[0].equals("chain") ? Program.Operation.NEGATE : Program.Operation.SUBTRACT;
            nodes.add(new Program.Node("node_" + i, operation, constant ? Program.ValueType.NONE : Program.ValueType.INTEGER,
                    Program.ValueType.INTEGER, constant ? Map.of("value", Integer.toString(i + 1)) : Map.of()));
            if (!constant) {
                edges.add(new Program.Edge("node_" + (i - 1), "node_" + i));
                if (parts[0].equals("fanin")) edges.add(new Program.Edge("node_0", "node_" + i));
            }
        }
        if (reversed) { Collections.reverse(nodes); Collections.reverse(edges); }
        return new Program(metadata, nodes, edges, 4096);
    }
    private static ProgramExecutionResult execute(TypedProgram program) {
        AgentId actor = new AgentId(OWNER);
        var world = new ProgramWorldView(1, 1, 0, 0, List.of(new ProgramWorldView.Cell(0, 0, false, 0)),
                Map.of(actor, new ProgramWorldView.Agent(actor, 0, 0, 0)));
        var execution = new ProgramExecutionSession(program, world, actor);
        execution.continueUntilPause();
        require(execution.result().complete() && execution.result().status().equals("COMPLETED"), "completed execution");
        return execution.result();
    }
    private static String rejection(Runnable operation) {
        try { operation.run(); throw new AssertionError("Expected rejection"); }
        catch (IllegalArgumentException | SecurityException expected) {
            return expected.getClass().getName() + ": " + expected.getMessage();
        }
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void write(Path path, byte[] value) throws Exception { Files.write(path, value, StandardOpenOption.CREATE_NEW); }
    private static String hash(byte[] value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
}
