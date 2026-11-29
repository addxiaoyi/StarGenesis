package dev.stargenesis.design;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintGraphContractTest {
    private static final UUID AUTHOR = new UUID(0, 71);
    private static final DesignMetadata METADATA = new DesignMetadata(new DesignId("test:graph"), 1,
            "1.0.0", AUTHOR, "graph-contract", List.of(), "", new DesignPermissions(true, true, Set.of()));
    private static final BlueprintBudget LARGE_BUDGET = new BlueprintBudget(128, 256, 1_000_000, 1_000_000);

    @Test
    void allSmallUndirectedGraphsAgreeWithIndependentBreadthFirstSearch() {
        int graphs = 0;
        for (int count = 1; count <= 5; count++) {
            List<Blueprint.Component> components = components(count);
            List<Blueprint.Connection> possible = new ArrayList<>();
            for (int from = 0; from < count; from++) {
                for (int to = from + 1; to < count; to++) possible.add(edge(from, to));
            }
            for (int mask = 0; mask < (1 << possible.size()); mask++) {
                List<Blueprint.Connection> edges = new ArrayList<>();
                for (int bit = 0; bit < possible.size(); bit++) {
                    if ((mask & (1 << bit)) != 0) edges.add(possible.get(bit));
                }
                boolean connected = connectedByBreadthFirstSearch(components, edges);
                for (int variant = 0; variant < 4; variant++) {
                    List<Blueprint.Component> ordered = new ArrayList<>(components);
                    List<Blueprint.Connection> oriented = new ArrayList<>(edges);
                    if ((variant & 1) != 0) Collections.reverse(ordered);
                    if ((variant & 2) != 0) {
                        Collections.reverse(oriented);
                        oriented.replaceAll(edge -> new Blueprint.Connection(edge.to(), edge.from()));
                    }
                    if (connected) {
                        Blueprint blueprint = assertDoesNotThrow(() -> new Blueprint(METADATA, ordered, oriented));
                        assertEquals(ordered, blueprint.components());
                        assertEquals(oriented, blueprint.connections());
                    } else {
                        assertRejected("Disconnected components", ordered, oriented);
                    }
                }
                graphs++;
            }
        }
        assertEquals(1099, graphs);
    }

    @Test
    void maximumGraphsAcceptReverseChainsAndCyclesButRejectAnIsolatedComponent() {
        List<Blueprint.Component> components = components(128);
        List<Blueprint.Connection> chain = new ArrayList<>();
        for (int index = 127; index > 0; index--) chain.add(edge(index, index - 1));
        assertEquals(128, new Blueprint(METADATA, components, chain).components().size());
        List<Blueprint.Connection> dense = denseEdges(128, 256);
        assertEquals(256, new Blueprint(METADATA, components, dense).connections().size());
        assertRejected("Disconnected components", components, denseEdges(127, 256));
    }

    @Test
    void validationPreservesFailurePriorityEvenAfterAllComponentsAreConnected() {
        List<Blueprint.Component> pair = components(2);
        Blueprint.Component overlap = new Blueprint.Component("overlap", "genesis:frame", 0, 0, 0, 0);
        assertRejected("Duplicate component ID", List.of(pair.getFirst(), pair.getFirst()), List.of(edge(0, 7)));
        assertRejected("Overlapping components", List.of(pair.getFirst(), overlap), List.of(edge(0, 7)));
        assertRejected("Unknown connection endpoint", pair, List.of(edge(0, 7), edge(0, 1), edge(1, 0)));
        assertRejected("Duplicate connection", pair, List.of(edge(0, 1), edge(1, 0), edge(0, 7)));
        assertRejected("Unknown connection endpoint", pair, List.of(edge(0, 1), edge(0, 7)));
        assertRejected("Duplicate connection", pair, List.of(edge(0, 1), edge(1, 0)));
    }

    @Test
    void acceptedInputsAreDefensivelyCopiedAndKeepTheirOrder() {
        List<Blueprint.Component> components = new ArrayList<>(components(3));
        List<Blueprint.Connection> connections = new ArrayList<>(List.of(edge(2, 1), edge(1, 0)));
        Blueprint blueprint = new Blueprint(METADATA, components, connections);
        components.clear(); connections.clear();
        assertEquals(3, blueprint.components().size());
        assertEquals(List.of(edge(2, 1), edge(1, 0)), blueprint.connections());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.components().clear());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.connections().clear());
    }

    @Test
    void analysisKeepsUnknownModulesBudgetsAndRangeIssuesInInputOrder() {
        List<Blueprint.Component> components = List.of(
                new Blueprint.Component("unknown_a", "test:missing_a", 0, 0, 0, 0),
                new Blueprint.Component("frame", "genesis:frame", -10, 0, 0, 0),
                new Blueprint.Component("core", ModuleCatalog.CORE_TYPE, -16, 0, 0, 0),
                new Blueprint.Component("relay", "genesis:relay", 16, 0, 0, 0),
                new Blueprint.Component("core_two", ModuleCatalog.CORE_TYPE, 8, 0, 0, 0),
                new Blueprint.Component("unknown_b", "test:missing_b", 1, 0, 0, 0));
        List<Blueprint.Connection> connections = List.of(
                new Blueprint.Connection("core", "frame"), new Blueprint.Connection("frame", "relay"),
                new Blueprint.Connection("unknown_a", "relay"), new Blueprint.Connection("relay", "core_two"),
                new Blueprint.Connection("frame", "core_two"), new Blueprint.Connection("unknown_b", "unknown_a"));
        BlueprintAnalyzer analyzer = new BlueprintAnalyzer(ModuleCatalog.standard(), new BlueprintBudget(3, 2, 10, 5));
        BlueprintAnalysis analysis = analyzer.analyze(new Blueprint(METADATA, components, connections));
        assertEquals(List.of("Unknown module type test:missing_a", "Unknown module type test:missing_b",
                "A blueprint must contain exactly one core module", "Component budget exceeded",
                "Connection budget exceeded", "Mass budget exceeded", "Energy budget exceeded",
                "Connection range exceeded for frame->relay", "Connection range exceeded for core_two->frame"), analysis.issues());
        assertEquals(23, analysis.totalMass());
        assertEquals(10, analysis.totalEnergy());
        assertEquals(320, analysis.maximumDurability());
        assertEquals(Map.of(ModuleCatalog.CORE_TYPE, 2, "genesis:frame", 1, "genesis:relay", 1), analysis.moduleCounts());
        assertEquals(Map.of(ModuleCapability.CORE_CONTROL, 2, ModuleCapability.STRUCTURE, 3,
                ModuleCapability.SIGNAL, 1), analysis.capabilityCounts());

        List<Blueprint.Component> reversed = new ArrayList<>(components); Collections.reverse(reversed);
        List<Blueprint.Connection> reversedEdges = new ArrayList<>(connections); Collections.reverse(reversedEdges);
        reversedEdges.replaceAll(edge -> new Blueprint.Connection(edge.to(), edge.from()));
        BlueprintAnalysis reordered = analyzer.analyze(new Blueprint(METADATA, reversed, reversedEdges));
        assertEquals(analysis.shapeHash(), reordered.shapeHash());
        assertEquals(List.of("Unknown module type test:missing_b", "Unknown module type test:missing_a",
                "A blueprint must contain exactly one core module", "Component budget exceeded",
                "Connection budget exceeded", "Mass budget exceeded", "Energy budget exceeded",
                "Connection range exceeded for core_two->frame", "Connection range exceeded for frame->relay"), reordered.issues());
    }

    @Test
    void disconnectedEditPreservesPreviewHistoryAndCheckpointAtMaximumSize() {
        List<Blueprint.Connection> chain = new ArrayList<>();
        for (int index = 127; index > 0; index--) chain.add(edge(index, index - 1));
        Blueprint blueprint = new Blueprint(METADATA, components(128), chain);
        DesignCodec codec = new DesignCodec();
        BlueprintEditorSession editor = BlueprintEditorSession.edit(AUTHOR, blueprint, ModuleCatalog.standard(), LARGE_BUDGET);
        editor.rotate("node_127");
        assertTrue(editor.preview().canSave());
        byte[] before = editor.encodeCheckpoint(codec);
        assertEquals("Disconnected components", assertThrows(IllegalArgumentException.class,
                () -> editor.disconnect("node_63", "node_64")).getMessage());
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        BlueprintEditorSession restored = BlueprintEditorSession.restoreCheckpoint(AUTHOR, before, codec,
                ModuleCatalog.standard(), LARGE_BUDGET);
        assertTrue(restored.undo());
        assertFalse(restored.canUndo());
        assertEquals(blueprint.components(), restored.draft().components());
        Blueprint saved = (Blueprint) codec.load(editor.save(codec));
        assertEquals(1, saved.components().getLast().rotation());
        assertFalse(editor.canUndo());
    }

    private static void assertRejected(String message, List<Blueprint.Component> components,
                                       List<Blueprint.Connection> connections) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> new Blueprint(METADATA, components, connections)).getMessage());
    }

    private static List<Blueprint.Component> components(int count) {
        List<Blueprint.Component> result = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            int row = index / 16, column = index % 16;
            result.add(new Blueprint.Component("node_" + index, index == 0 ? ModuleCatalog.CORE_TYPE : "genesis:frame",
                    row % 2 == 0 ? column : 15 - column, 0, row, 0));
        }
        return result;
    }

    private static Blueprint.Connection edge(int from, int to) {
        return new Blueprint.Connection("node_" + from, "node_" + to);
    }

    private static List<Blueprint.Connection> denseEdges(int count, int edges) {
        List<Blueprint.Connection> result = new ArrayList<>();
        for (int offset = 1; offset < count && result.size() < edges; offset++) {
            for (int to = count - 1; to >= offset && result.size() < edges; to--) result.add(edge(to, to - offset));
        }
        return result;
    }

    private static boolean connectedByBreadthFirstSearch(List<Blueprint.Component> components,
                                                         List<Blueprint.Connection> edges) {
        Map<String, Set<String>> neighbours = new java.util.HashMap<>();
        for (Blueprint.Component component : components) neighbours.put(component.id(), new HashSet<>());
        for (Blueprint.Connection edge : edges) {
            neighbours.get(edge.from()).add(edge.to());
            neighbours.get(edge.to()).add(edge.from());
        }
        Set<String> reached = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(components.getFirst().id());
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (reached.add(id)) pending.addAll(neighbours.get(id));
        }
        return reached.size() == components.size();
    }
}
