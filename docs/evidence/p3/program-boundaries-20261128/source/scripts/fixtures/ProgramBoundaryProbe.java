import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.node.ObjectNode;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Runs against packaged old/new plugins; generated Unicode digits are valid integer parameters. */
public final class ProgramBoundaryProbe {
    private static final UUID OWNER = new UUID(0, 1);
    private static final String ONE = "0".repeat(127) + "1";
    private static volatile Object sink;
    private final DesignCodec codec = new DesignCodec();
    private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }
    public static void main(String[] args) throws Exception {
        var probe = new ProgramBoundaryProbe();
        switch (args[0]) {
            case "prepare" -> probe.prepare(Path.of(args[1]));
            case "verify" -> probe.verify(Path.of(args[1]), Path.of(args[2]));
            case "measure" -> probe.measure(Path.of(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            default -> throw new IllegalArgumentException("prepare DIR | verify INPUT_DIR OUTPUT_DIR | measure INPUT WARMUP ITERATIONS");
        }
    }
    private void prepare(Path directory) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("near-limit.json"), codec.writeEdited(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES - 1), OWNER));
        Files.writeString(directory.resolve("at-limit.json"), codec.writeEdited(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES), OWNER));
        for (int excess : new int[] {1, 32, 64}) {
            ObjectNode root = new ObjectMapper().valueToTree(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES + excess));
            root.put("kind", "PROGRAM");
            Files.writeString(directory.resolve("overflow-" + excess + ".json"), root.toString());
        }
        for (int count : new int[] {64, 256}) {
            List<Program.Node> nodes = new ArrayList<>();
            for (int i = 0; i < count; i++) nodes.add(new Program.Node("n" + "x".repeat(55) + String.format(Locale.ROOT, "%03d", i),
                    Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "0")));
            var metadata = new DesignMetadata(new DesignId("test:history"), 1, "1.0.0", OWNER, "probe", List.of(), "", new DesignPermissions(false, false, Set.of()));
            var program = (Program) codec.load(codec.writeEdited(new Program(metadata, nodes, List.of(), count), OWNER));
            var editor = ProgramEditorSession.edit(OWNER, program);
            for (int edit = 0; edit < 40; edit++) editor.updateParameters(nodes.getLast().id(), Map.of("value", Integer.toString(edit + 1)));
            Files.write(directory.resolve("history-" + count + ".editor"), editor.encodeCheckpoint(codec));
        }
    }
    private void verify(Path input, Path output) throws Exception {
        Files.createDirectories(output);
        Map<String, Object> findings = new TreeMap<>();
        for (int excess : new int[] {1, 32, 64}) {
            String json = Files.readString(input.resolve("overflow-" + excess + ".json"));
            Map<String, Object> finding = new TreeMap<>();
            try {
                String sealed = codec.seal(json);
                finding.put("rejected", false); finding.put("sealed_bytes", bytes(sealed));
                try { codec.load(sealed); finding.put("reloadable", true); }
                catch (IllegalArgumentException expected) { finding.put("reloadable", false); }
                Files.writeString(output.resolve("overflow-" + excess + "-sealed.json"), sealed);
            } catch (IllegalArgumentException expected) { finding.put("rejected", true); }
            findings.put("seal_" + excess, finding);
        }
        Program near = (Program) codec.load(Files.readString(input.resolve("near-limit.json")));
        ProgramEditorSession editor = ProgramEditorSession.edit(OWNER, near);
        String id = near.nodes().getLast().id();
        editor.updateParameters(id, Map.of("true_dx", "\u0660" + ONE.substring(1)));
        byte[] before = editor.encodeCheckpoint(codec);
        Files.write(output.resolve("boundary-before.editor"), before);
        boolean rejected = false;
        try { editor.updateParameters(id, Map.of("true_dx", "\u0660\u0660" + ONE.substring(2))); }
        catch (IllegalArgumentException expected) { rejected = true; }
        byte[] after = editor.encodeCheckpoint(codec);
        Files.write(output.resolve("boundary-after.editor"), after);
        findings.put("growth_rejected", rejected);
        findings.put("growth_preserves_checkpoint", Arrays.equals(before, after));
        try { ProgramEditorSession.resume(OWNER, after, codec); findings.put("growth_reloadable", true); }
        catch (IllegalArgumentException expected) { findings.put("growth_reloadable", false); }
        Program exact = (Program) codec.load(Files.readString(input.resolve("at-limit.json")));
        ProgramEditorSession preview = ProgramEditorSession.edit(OWNER, exact);
        preview.preview(); byte[] previewBefore = preview.encodeCheckpoint(codec);
        try { preview.updateParameters(id, Map.of("true_dx", "\u0660" + ONE.substring(1))); }
        catch (IllegalArgumentException expected) { /* Assessed by bytes and save below. */ }
        findings.put("preview_preserved", Arrays.equals(previewBefore, preview.encodeCheckpoint(codec)));
        try { findings.put("preview_save_original", codec.load(preview.save(codec)).equals(exact)); }
        catch (IllegalStateException expected) { findings.put("preview_save_original", false); }
        Files.writeString(output.resolve("boundaries.json"), new ObjectMapper().writeValueAsString(findings));
        for (int count : new int[] {64, 256}) {
            Path directory = output.resolve("history-" + count); Files.createDirectories(directory);
            ProgramEditorSession restored = ProgramEditorSession.resume(OWNER, Files.readAllBytes(input.resolve("history-" + count + ".editor")), codec);
            String target = restored.draft().nodes().getLast().id();
            record(directory, "initial", restored);
            restored.updateParameters(target, Map.of("value", "999")); record(directory, "edited", restored);
            restored.preview(); record(directory, "previewed", restored);
            restored.save(codec); record(directory, "saved", restored);
            restored.updateParameters(target, Map.of("value", "42"));
            restored.updateParameters(target, Map.of("value", "43"));
            if (!restored.undo()) throw new AssertionError(); record(directory, "undone", restored);
            var resumed = ProgramEditorSession.resume(OWNER, restored.encodeCheckpoint(codec), codec);
            record(directory, "resumed", resumed);
        }
    }
    private void record(Path directory, String name, ProgramEditorSession editor) throws Exception {
        Files.write(directory.resolve(name + ".editor"), editor.encodeCheckpoint(codec));
        Files.writeString(directory.resolve(name + "-draft.json"), codec.writeEdited(editor.draft(), OWNER));
        Files.writeString(directory.resolve(name + "-saved.json"), codec.writeEdited(editor.saved(), OWNER));
    }
    private void measure(Path input, int warmup, int iterations) throws Exception {
        if (warmup < 1 || warmup > 10000 || iterations < 1 || iterations > 10000) throw new IllegalArgumentException();
        ProgramEditorSession editor = ProgramEditorSession.resume(OWNER, Files.readAllBytes(input), codec);
        String id = editor.draft().nodes().getLast().id();
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        List<Map<String, String>> changes = List.of(Map.of("value", "1"), Map.of("value", "2"));
        for (int i = 0; i < warmup; i++) { editor.updateParameters(id, changes.get(i % 2)); sink = editor.draft(); }
        System.out.printf(Locale.ROOT, "{\"java\":\"%s\",\"nodes\":%d,\"warmup\":%d}%n", System.getProperty("java.version"), editor.draft().nodes().size(), warmup);
        for (int round = 0; round < 5; round++) {
            long allocated = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
            for (int i = 0; i < iterations; i++) { editor.updateParameters(id, changes.get(i % 2)); sink = editor.draft(); }
            long elapsed = System.nanoTime() - start;
            allocated = memory.getThreadAllocatedBytes(thread) - allocated;
            System.out.printf(Locale.ROOT, "{\"round\":%d,\"iterations\":%d,\"ns_per_op\":%.3f,\"bytes_per_op\":%.3f}%n", round, iterations, (double) elapsed / iterations, (double) allocated / iterations);
        }
        byte[] checkpoint = editor.encodeCheckpoint(codec);
        if (!Arrays.equals(checkpoint, ProgramEditorSession.resume(OWNER, checkpoint, codec).encodeCheckpoint(codec))) throw new AssertionError("Cannot resume measured editor");
    }

    /** Arabic zero is a valid decimal digit and adds exactly one UTF-8 byte to a numeric parameter. */
    private Program programAtSize(int count, int signedBytes) {
        List<DesignDependency> dependencies = new ArrayList<>();
        Set<UUID> editors = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            dependencies.add(new DesignDependency(new DesignId("a:" + "d".repeat(90) + String.format(Locale.ROOT, "%03d", i)),
                    "999999.999999.999999", "0".repeat(64)));
            editors.add(new UUID(0, i + 2));
        }
        var metadata = new DesignMetadata(new DesignId("test:large"), 1, "1.0.0", OWNER, "s".repeat(512),
                dependencies, "", new DesignPermissions(true, true, editors));
        List<Program.Node> nodes = new ArrayList<>();
        List<Program.Edge> edges = new ArrayList<>();
        String first = "b".repeat(64);
        nodes.add(new Program.Node(first, Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.BOOLEAN, Map.of("value", "true")));
        for (int i = 1; i < count; i++) {
            String id = "n".repeat(61) + String.format(Locale.ROOT, "%03d", i);
            nodes.add(new Program.Node(id, Program.Operation.VECTOR_SELECT, Program.ValueType.BOOLEAN, Program.ValueType.VECTOR,
                    Map.of("true_dx", ONE, "true_dy", "0".repeat(128), "false_dx", "0".repeat(128), "false_dy", ONE)));
            edges.add(new Program.Edge(first, id));
        }
        int extraBytes = signedBytes - bytes(codec.writeEdited(new Program(metadata, nodes, edges, 256), OWNER));
        if (extraBytes <= 0) throw new AssertionError();
        for (int i = 1; i < nodes.size() && extraBytes > 0; i++) {
            Program.Node previous = nodes.get(i);
            Map<String, String> parameters = new TreeMap<>(previous.parameters());
            for (String key : List.copyOf(parameters.keySet())) {
                char[] value = parameters.get(key).toCharArray();
                for (int j = 0; j < value.length && extraBytes > 0; j++) {
                    if (value[j] == '0') { value[j] = '\u0660'; extraBytes--; }
                }
                parameters.put(key, new String(value));
            }
            nodes.set(i, new Program.Node(previous.id(), previous.operation(), previous.inputType(), previous.outputType(), parameters));
        }
        if (extraBytes != 0) throw new AssertionError();
        return new Program(metadata, nodes, edges, 256);
    }
}
