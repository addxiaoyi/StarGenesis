import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.*;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import dev.stargenesis.internal.jackson.databind.SerializationFeature;

import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;

/** Packaged interpreter equivalence and allocation probe; compilation and world creation precede measurement. */
public final class ProgramExecutionProbe {
    private static final AgentId ACTOR = new AgentId(new UUID(0, 1));
    private static final DesignCodec CODEC = new DesignCodec();
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "prepare" -> prepare(Path.of(args[1]));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]));
            case "measure" -> measure(Path.of(args[1]), args[2], Integer.parseInt(args[3]), Integer.parseInt(args[4]));
            default -> throw new IllegalArgumentException("prepare DIR | verify INPUT OUTPUT | measure INPUT execution|result WARMUP ITERATIONS");
        }
    }

    private static void prepare(Path directory) throws Exception {
        Files.createDirectories(directory);
        for (int size : new int[] {64, 256}) {
            List<Program.Node> nodes = new ArrayList<>();
            List<Program.Edge> edges = new ArrayList<>();
            nodes.add(node(id(0), Program.Operation.SENSE, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("field", "tick")));
            nodes.add(node(id(1), Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "1")));
            for (int i = 2; i < size - 1; i++) {
                nodes.add(node(id(i), Program.Operation.ADD, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()));
                edges.add(new Program.Edge(id(i == 2 ? 0 : i - 1), id(i)));
                edges.add(new Program.Edge(id(1), id(i)));
            }
            nodes.add(node(id(size - 1), Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of()));
            // Source order is intentionally different from deterministic compiled order.
            Collections.reverse(nodes);
            write(directory, "chain-" + size, nodes, edges, size);
            write(directory, "budget-" + size, nodes, edges, size - 2);
        }
        List<Program.Node> nodes = new ArrayList<>();
        List<Program.Edge> edges = new ArrayList<>();
        nodes.add(node("int_a", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "-19")));
        nodes.add(node("int_b", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "6")));
        nodes.add(node("bool_a", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.BOOLEAN, Map.of("value", "true")));
        nodes.add(node("bool_b", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.BOOLEAN, Map.of("value", "false")));
        nodes.add(node("resource_a", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.RESOURCE, Map.of("value", "7")));
        for (Program.Operation operation : Program.Operation.values()) {
            String name = "op_" + operation.name().toLowerCase(Locale.ROOT);
            Program.ValueType in = Program.ValueType.NONE, out = Program.ValueType.INTEGER;
            Map<String, String> parameters = Map.of();
            List<String> inputs = List.of();
            switch (operation) {
                case SENSE -> { out = Program.ValueType.RESOURCE; parameters = Map.of("field", "resource_here"); }
                case CONSTANT -> parameters = Map.of("value", "17");
                case VECTOR -> { out = Program.ValueType.VECTOR; parameters = Map.of("dx", "0", "dy", "-1"); }
                case WAIT -> out = Program.ValueType.NONE;
                case COMPARE -> { in = Program.ValueType.INTEGER; out = Program.ValueType.BOOLEAN; inputs = List.of("int_a"); parameters = Map.of("operator", "LT", "value", "0"); }
                case AND, OR, XOR -> { in = Program.ValueType.BOOLEAN; out = Program.ValueType.BOOLEAN; inputs = List.of("bool_a", "bool_b"); }
                case NOT -> { in = Program.ValueType.BOOLEAN; out = Program.ValueType.BOOLEAN; inputs = List.of("bool_b"); }
                case EQUAL -> { in = Program.ValueType.INTEGER; out = Program.ValueType.BOOLEAN; inputs = List.of("int_a", "int_b"); }
                case ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER, MIN, MAX -> { in = Program.ValueType.INTEGER; inputs = List.of("int_a", "int_b"); }
                case ABS, NEGATE -> { in = Program.ValueType.INTEGER; inputs = List.of("int_a"); }
                case CLAMP -> { in = Program.ValueType.INTEGER; inputs = List.of("int_a"); parameters = Map.of("min", "0", "max", "10"); }
                case SELECT -> { in = Program.ValueType.BOOLEAN; inputs = List.of("bool_b"); parameters = Map.of("true_value", "11", "false_value", "23"); }
                case VECTOR_SELECT -> { in = Program.ValueType.BOOLEAN; out = Program.ValueType.VECTOR; inputs = List.of("bool_a"); parameters = Map.of("true_dx", "1", "true_dy", "0", "false_dx", "0", "false_dy", "1"); }
                case MOVE -> { in = Program.ValueType.VECTOR; out = Program.ValueType.NONE; inputs = List.of("op_vector_select"); }
                case HARVEST, DEPOSIT -> { in = Program.ValueType.RESOURCE; out = Program.ValueType.NONE; inputs = List.of("resource_a"); }
            }
            nodes.add(node(name, operation, in, out, parameters));
            for (String input : inputs) edges.add(new Program.Edge(input, name));
        }
        write(directory, "all-operations", nodes, edges, 64);
        for (Program.Operation operation : List.of(Program.Operation.ADD, Program.Operation.SUBTRACT,
                Program.Operation.MULTIPLY, Program.Operation.DIVIDE, Program.Operation.REMAINDER,
                Program.Operation.ABS, Program.Operation.NEGATE)) {
            String first = operation == Program.Operation.ADD || operation == Program.Operation.MULTIPLY
                    ? Long.toString(Long.MAX_VALUE) : Long.toString(Long.MIN_VALUE);
            String second = operation == Program.Operation.DIVIDE || operation == Program.Operation.REMAINDER ? "0" : "2";
            List<Program.Node> failed = new ArrayList<>(List.of(
                    node("a_wait", Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of()),
                    node("b_first", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", first)),
                    node("c_second", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", second)),
                    node("d_failure", operation, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of())));
            List<Program.Edge> failedEdges = new ArrayList<>(List.of(new Program.Edge("b_first", "d_failure")));
            if (operation != Program.Operation.ABS && operation != Program.Operation.NEGATE)
                failedEdges.add(new Program.Edge("c_second", "d_failure"));
            write(directory, "error-" + operation.name().toLowerCase(Locale.ROOT), failed, failedEdges, 16);
        }
    }

    private static void verify(Path input, Path output) throws Exception {
        Files.createDirectories(output);
        try (var files = Files.list(input)) {
            for (Path file : files.sorted().toList()) {
                TypedProgram program = compile(file);
                Map<String, Object> recorded = new TreeMap<>();
                ProgramExecutionResult reference = null;
                for (String mode : List.of("continue", "step", "breakpoints")) {
                    var session = new ProgramExecutionSession(program, world(), ACTOR);
                    if (mode.equals("breakpoints")) program.instructions().forEach(i -> session.addBreakpoint(i.id()));
                    List<ProgramExecutionResult> views = new ArrayList<>();
                    List<ProgramDebugEvent> pauses = new ArrayList<>();
                    while (!session.complete()) {
                        views.add(session.result());
                        pauses.add(mode.equals("step") ? session.stepInstruction() : session.continueUntilPause());
                    }
                    ProgramExecutionResult result = session.result();
                    if (reference == null) reference = result;
                    else if (!reference.equals(result)) throw new AssertionError("Debug modes diverged: " + file);
                    ProgramExecutionResult terminal = session.result();
                    session.stepInstruction(); session.continueUntilPause();
                    if (!terminal.equals(session.result())) throw new AssertionError("Terminal state changed");
                    if (!result.status().equals("COMPLETED") && !result.commands().isEmpty()) throw new AssertionError("Failed run retains actions");
                    recorded.put(mode, Map.of("views", views, "pauses", pauses, "result", result));
                }
                Files.writeString(output.resolve(file.getFileName()), JSON.writeValueAsString(recorded));
            }
        }
    }

    private static void measure(Path input, String mode, int warmup, int iterations) throws Exception {
        if (!Set.of("execution", "result").contains(mode) || warmup < 1 || iterations < 1) throw new IllegalArgumentException();
        TypedProgram program = compile(input);
        ProgramWorldView view = world();
        ProgramExecutionSession existing = new ProgramExecutionSession(program, view, ACTOR);
        existing.continueUntilPause();
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters required");
        memory.setThreadAllocatedMemoryEnabled(true);
        for (int i = 0; i < warmup; i++) run(mode, program, view, existing);
        long thread = Thread.currentThread().threadId();
        System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"), "mode", mode,
                "instructions", program.instructions().size(), "warmup", warmup)));
        for (int round = 0; round < 5; round++) {
            long allocated = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
            for (int i = 0; i < iterations; i++) run(mode, program, view, existing);
            long elapsed = System.nanoTime() - start;
            allocated = memory.getThreadAllocatedBytes(thread) - allocated;
            System.out.println(JSON.writeValueAsString(Map.of("round", round, "iterations", iterations,
                    "ns_per_op", (double) elapsed / iterations, "bytes_per_op", (double) allocated / iterations)));
        }
        if (!existing.result().status().equals("COMPLETED")) throw new AssertionError();
    }

    private static void run(String mode, TypedProgram program, ProgramWorldView view, ProgramExecutionSession existing) {
        if (mode.equals("result")) { sink = existing.result(); return; }
        var session = new ProgramExecutionSession(program, view, ACTOR);
        session.continueUntilPause();
        sink = session.result();
    }
    private static TypedProgram compile(Path file) throws Exception { return new ProgramCompiler().compile((Program) CODEC.load(Files.readString(file))); }
    private static ProgramWorldView world() {
        return new ProgramWorldView(1, 1, 12, 5, List.of(new ProgramWorldView.Cell(0, 0, false, 3)),
                Map.of(ACTOR, new ProgramWorldView.Agent(ACTOR, 0, 0, 7)));
    }
    private static void write(Path directory, String name, List<Program.Node> nodes, List<Program.Edge> edges, int budget) throws Exception {
        var metadata = new DesignMetadata(new DesignId("test:execution"), 1, "1.0.0", ACTOR.value(), "execution-probe", List.of(), "", new DesignPermissions(false, false, Set.of()));
        Files.writeString(directory.resolve(name + ".json"), CODEC.writeEdited(new Program(metadata, nodes, edges, budget), ACTOR.value()));
    }
    private static String id(int index) { return String.format(Locale.ROOT, "node_%03d", index); }
    private static Program.Node node(String id, Program.Operation op, Program.ValueType in, Program.ValueType out, Map<String, String> parameters) {
        return new Program.Node(id, op, in, out, parameters);
    }
}
