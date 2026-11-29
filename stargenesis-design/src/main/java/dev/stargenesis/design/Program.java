package dev.stargenesis.design;

import dev.stargenesis.api.design.*;
import java.util.*;

/** Declarative, versioned P3 behavior graph compiled into a bounded typed IR. */
public record Program(DesignMetadata metadata, List<Node> nodes, List<Edge> edges,
                      int maxInstructionsPerStep) implements DesignDocument {
    public Program {
        Checks.metadata(metadata); nodes = List.copyOf(nodes); edges = List.copyOf(edges);
        Checks.range(nodes.size(), 1, 256, "nodes"); Checks.range(edges.size(), 0, 512, "edges");
        Checks.range(maxInstructionsPerStep, 1, 4096, "maxInstructionsPerStep");
        Map<String, Integer> indexed = HashMap.newHashMap(nodes.size());
        for (int index = 0; index < nodes.size(); index++) {
            if (indexed.putIfAbsent(nodes.get(index).id(), index) != null) Checks.fail("Duplicate node ID");
        }
        int[] inputCounts = new int[nodes.size()];
        if (!edges.isEmpty()) {
            // Local adjacency uses edge index + 1; zero ends a chain. Caller edge order stays intact.
            int[] firstOutgoing = new int[nodes.size()], nextOutgoing = new int[edges.size()], targets = new int[edges.size()];
            Set<Edge> pairs = HashSet.newHashSet(edges.size());
            for (int index = 0; index < edges.size(); index++) {
                Edge edge = edges.get(index);
                Integer from = indexed.get(edge.from()), to = indexed.get(edge.to());
                if (from == null || to == null) Checks.fail("Unknown edge endpoint");
                if (!pairs.add(edge)) Checks.fail("Duplicate edge");
                if (nodes.get(from).outputType() != nodes.get(to).inputType()) Checks.fail("Edge type mismatch");
                inputCounts[to]++;
                targets[index] = to;
                nextOutgoing[index] = firstOutgoing[from];
                firstOutgoing[from] = index + 1;
            }
            int[] remaining = inputCounts.clone(), ready = new int[nodes.size()];
            int head = 0, tail = 0;
            for (int index = 0; index < remaining.length; index++) if (remaining[index] == 0) ready[tail++] = index;
            while (head < tail) {
                for (int outgoing = firstOutgoing[ready[head++]]; outgoing != 0; outgoing = nextOutgoing[outgoing - 1]) {
                    int target = targets[outgoing - 1];
                    if (--remaining[target] == 0) ready[tail++] = target;
                }
            }
            if (tail != nodes.size()) Checks.fail("Unbounded graph cycle rejected; explicit bounded iteration is future IR");
        }
        for (int index = 0; index < nodes.size(); index++) ProgramSemantics.validateEdgeCounts(nodes.get(index), inputCounts[index]);
    }
    @Override public DesignKind kind() { return DesignKind.PROGRAM; }
    public enum ValueType { NONE, BOOLEAN, INTEGER, VECTOR, RESOURCE }
    public enum Operation {
        SENSE, CONSTANT, COMPARE, AND, NOT, MOVE, HARVEST, DEPOSIT, WAIT,
        OR, XOR, EQUAL, VECTOR, ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER,
        MIN, MAX, ABS, NEGATE, CLAMP, SELECT, VECTOR_SELECT
    }
    public record Node(String id, Operation operation, ValueType inputType, ValueType outputType,
                       Map<String, String> parameters) {
        public Node {
            Checks.token(id); Objects.requireNonNull(operation); Objects.requireNonNull(inputType);
            Objects.requireNonNull(outputType); parameters = Map.copyOf(parameters);
            Checks.range(parameters.size(), 0, 16, "parameters");
            parameters.forEach((key, value) -> {
                Checks.token(key);
                if (value.length() > 128 || value.chars().anyMatch(c -> c < 32)) Checks.fail("Invalid parameter value");
            });
            ProgramSemantics.validateNode(operation, inputType, outputType, parameters);
        }
    }
    public record Edge(String from, String to) {
        public Edge { Checks.token(from); Checks.token(to); }
    }
}
