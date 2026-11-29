package dev.stargenesis.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgramGraphContractTest {
    private static final UUID AUTHOR = new UUID(0, 81);
    private static final DesignMetadata METADATA = new DesignMetadata(new DesignId("test:program-graph"), 1,
            "1.0.0", AUTHOR, "graph-contract", List.of(), "", new DesignPermissions(false, false, Set.of()));
    private static final String CYCLE = "Unbounded graph cycle rejected; explicit bounded iteration is future IR";

    @Test
    void allSmallDirectedGraphsAgreeWithIndependentDepthFirstCycleDetection() {
        int graphs = 0;
        for (int count = 1; count <= 4; count++) {
            List<Program.Edge> possible = new ArrayList<>();
            for (int from = 0; from < count; from++) {
                for (int to = 0; to < count; to++) if (from != to) possible.add(edge(from, to));
            }
            for (int mask = 0; mask < (1 << possible.size()); mask++) {
                List<Program.Edge> edges = new ArrayList<>();
                boolean[][] graph = new boolean[count][count];
                int[] inputs = new int[count];
                for (int bit = 0; bit < possible.size(); bit++) {
                    if ((mask & (1 << bit)) == 0) continue;
                    Program.Edge edge = possible.get(bit);
                    int from = Integer.parseInt(edge.from().substring(5)), to = Integer.parseInt(edge.to().substring(5));
                    edges.add(edge); graph[from][to] = true; inputs[to]++;
                }
                List<Program.Node> nodes = new ArrayList<>();
                for (int i = 0; i < count; i++) nodes.add(booleanNode("node_" + i, inputs[i]));
                boolean cyclic = cyclic(graph);
                for (int variant = 0; variant < 4; variant++) {
                    List<Program.Node> orderedNodes = new ArrayList<>(nodes);
                    List<Program.Edge> orderedEdges = new ArrayList<>(edges);
                    if ((variant & 1) != 0) Collections.reverse(orderedNodes);
                    if ((variant & 2) != 0) Collections.reverse(orderedEdges);
                    String invalidCount = orderedNodes.stream().filter(node -> inputs[Integer.parseInt(node.id().substring(5))] > 2)
                            .map(node -> "Invalid input count for AND node " + node.id()).findFirst().orElse(null);
                    if (cyclic || invalidCount != null) rejected(cyclic ? CYCLE : invalidCount, orderedNodes, orderedEdges);
                    else {
                        Program accepted = assertDoesNotThrow(() -> program(orderedNodes, orderedEdges));
                        assertEquals(orderedNodes, accepted.nodes());
                        assertEquals(orderedEdges, accepted.edges());
                    }
                }
                graphs++;
            }
        }
        assertEquals(4165, graphs);
    }

    @Test
    void maximumGraphsValidateAllEdgesAndRejectCyclesBeforeArity() {
        List<Program.Node> nodes = new ArrayList<>();
        List<Program.Edge> edges = new ArrayList<>();
        for (int i = 0; i < 256; i++) {
            nodes.add(booleanNode("node_" + i, i < 2 ? 0 : 2));
            if (i >= 2) { edges.add(edge(i - 1, i)); edges.add(edge(i - 2, i)); }
        }
        Collections.reverse(nodes); Collections.reverse(edges);
        assertEquals(508, program(nodes, edges).edges().size());
        List<Program.Edge> invalid = new ArrayList<>(edges); invalid.add(edge(255, 999));
        rejected("Unknown edge endpoint", nodes, invalid);
        invalid.set(invalid.size() - 1, edges.getFirst());
        rejected("Duplicate edge", nodes, invalid);
        List<Program.Node> ring = new ArrayList<>();
        List<Program.Edge> ringEdges = new ArrayList<>();
        for (int i = 0; i < 256; i++) {
            ring.add(booleanNode("node_" + i, 2));
            ringEdges.add(edge((i + 255) % 256, i)); ringEdges.add(edge((i + 254) % 256, i));
        }
        assertEquals(512, ringEdges.size());
        rejected(CYCLE, ring, ringEdges);
        ringEdges.add(edge(0, 999));
        rejected("edges outside 0..512", ring, ringEdges);
        rejected(CYCLE, List.of(booleanNode("node_0", 2)), List.of(edge(0, 0)));
        nodes.add(booleanNode("extra", 0));
        rejected("nodes outside 1..256", nodes, List.of());
    }

    @Test
    void mixedErrorsKeepTheirPriorityAndInputOrder() {
        Program.Node constant = booleanNode("node_0", 0), unary = booleanNode("node_1", 1);
        Program.Node integer = new Program.Node("integer", Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.INTEGER, Map.of("value", "1"));
        List<Program.Node> nodes = List.of(constant, unary, integer);
        Program.Edge mismatch = new Program.Edge("integer", "node_1");
        rejected("Duplicate node ID", List.of(constant, unary, constant), List.of(edge(0, 999)));
        rejected("Unknown edge endpoint", nodes, List.of(edge(0, 999), mismatch));
        rejected("Edge type mismatch", nodes, List.of(mismatch, edge(0, 999)));
        rejected("Duplicate edge", nodes, List.of(edge(0, 1), edge(0, 1), mismatch));
        rejected("Unknown edge endpoint", nodes, List.of(edge(0, 1), edge(0, 999), edge(0, 1)));
        rejected("Edge type mismatch", nodes, List.of(edge(1, 0)));
        Program.Node another = booleanNode("node_2", 1);
        rejected("Invalid input count for NOT node node_2", List.of(another, unary, constant), List.of());
        rejected("Invalid input count for NOT node node_1", List.of(unary, another, constant), List.of());
        rejected(CYCLE, List.of(another, unary), List.of(edge(1, 1)));
    }

    @Test
    void equalButDistinctEdgeObjectsAndCollidingIdentifiersRetainTheirMeaning() {
        assertEquals("an".hashCode(), "c0".hashCode());
        List<Program.Node> nodes = List.of(booleanNode("an", 0), booleanNode("c0", 0), booleanNode("target", 2));
        List<Program.Edge> edges = List.of(new Program.Edge("an", "target"), new Program.Edge("c0", "target"));
        assertEquals(edges, program(nodes, edges).edges());
        rejected("Duplicate edge", nodes, List.of(edges.getFirst(),
                new Program.Edge(new String("an"), new String("target")), edges.getLast()));
    }

    @Test
    void callerListsRemainIndependentAndOrderedCompilerInputsArePreserved() {
        Program.Node first = new Program.Node("first", Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.INTEGER, Map.of("value", "19"));
        Program.Node second = new Program.Node("second", Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.INTEGER, Map.of("value", "6"));
        Program.Node difference = new Program.Node("difference", Program.Operation.SUBTRACT, Program.ValueType.INTEGER,
                Program.ValueType.INTEGER, Map.of());
        List<Program.Node> nodes = new ArrayList<>(List.of(difference, second, first));
        List<Program.Edge> edges = new ArrayList<>(List.of(new Program.Edge("second", "difference"), new Program.Edge("first", "difference")));
        Program accepted = program(nodes, edges);
        List<Program.Edge> expected = List.copyOf(edges);
        nodes.clear(); edges.clear();
        assertEquals(expected, accepted.edges());
        assertEquals(List.of(difference, second, first), accepted.nodes());
        assertThrows(UnsupportedOperationException.class, () -> accepted.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> accepted.edges().clear());
        TypedProgram compiled = new ProgramCompiler().compile(accepted);
        assertEquals(List.of("first", "second", "difference"), compiled.instructions().stream().map(TypedProgram.Instruction::id).toList());
        assertEquals(List.of(1, 0), compiled.instructions().getLast().inputs());
    }

    @Test
    void rejectedCycleAtMaximumSizePreservesPreviewUndoAndCheckpoint() {
        List<Program.Node> nodes = new ArrayList<>(); List<Program.Edge> edges = new ArrayList<>();
        nodes.add(new Program.Node("node_0", Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.INTEGER, Map.of("value", "1")));
        for (int i = 1; i < 256; i++) {
            nodes.add(new Program.Node("node_" + i, Program.Operation.NEGATE, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()));
            edges.add(edge(i - 1, i));
        }
        Program original = program(nodes, edges);
        DesignCodec codec = new DesignCodec();
        ProgramEditorSession editor = ProgramEditorSession.edit(AUTHOR, original);
        editor.updateParameters("node_0", Map.of("value", "11")); editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        assertEquals(CYCLE, assertThrows(IllegalArgumentException.class,
                () -> editor.replaceInputs("node_127", List.of("node_255"))).getMessage());
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        ProgramEditorSession restored = ProgramEditorSession.resume(AUTHOR, before, codec);
        assertTrue(restored.undo()); assertFalse(restored.canUndo());
        assertEquals(original.nodes(), restored.draft().nodes());
        assertEquals(original.edges(), restored.draft().edges());
        Program saved = (Program) codec.load(editor.save(codec));
        assertEquals("11", saved.nodes().getFirst().parameters().get("value")); assertFalse(editor.canUndo());
    }

    private static Program program(List<Program.Node> nodes, List<Program.Edge> edges) {
        return new Program(METADATA, nodes, edges, 4096);
    }
    private static Program.Edge edge(int from, int to) { return new Program.Edge("node_" + from, "node_" + to); }
    private static Program.Node booleanNode(String id, int inputs) {
        return new Program.Node(id, inputs == 0 ? Program.Operation.CONSTANT : inputs == 1 ? Program.Operation.NOT : Program.Operation.AND,
                inputs == 0 ? Program.ValueType.NONE : Program.ValueType.BOOLEAN, Program.ValueType.BOOLEAN,
                inputs == 0 ? Map.of("value", "true") : Map.of());
    }
    private static void rejected(String message, List<Program.Node> nodes, List<Program.Edge> edges) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> program(nodes, edges)).getMessage());
    }
    private static boolean cyclic(boolean[][] graph) {
        int[] state = new int[graph.length];
        for (int node = 0; node < graph.length; node++) if (visit(graph, node, state)) return true;
        return false;
    }
    private static boolean visit(boolean[][] graph, int node, int[] state) {
        if (state[node] == 1) return true;
        if (state[node] == 2) return false;
        state[node] = 1;
        for (int next = 0; next < graph.length; next++) if (graph[node][next] && visit(graph, next, state)) return true;
        state[node] = 2;
        return false;
    }
}
