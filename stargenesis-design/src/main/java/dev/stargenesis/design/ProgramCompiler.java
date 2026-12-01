package dev.stargenesis.design;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

public final class ProgramCompiler {
    public TypedProgram compile(Program program) {
        java.util.Objects.requireNonNull(program, "program");
        List<Program.Node> nodes = program.nodes();
        List<Program.Edge> edges = program.edges();
        int nodeCount = nodes.size(), edgeCount = edges.size();
        Map<String, Integer> nodeIndexes = HashMap.newHashMap(nodeCount);
        for (int index = 0; index < nodeCount; index++) nodeIndexes.put(nodes.get(index).id(), index);

        int[] firstInput = new int[nodeCount], firstDependent = new int[nodeCount];
        int[] nextInput = new int[edgeCount], nextDependent = new int[edgeCount];
        int[] sources = new int[edgeCount], targets = new int[edgeCount], inputCounts = new int[nodeCount];
        // Edge index + 1 links each chain; reverse insertion retains the caller's input order.
        for (int index = edgeCount - 1; index >= 0; index--) {
            Program.Edge edge = edges.get(index);
            int source = nodeIndexes.get(edge.from()), target = nodeIndexes.get(edge.to());
            sources[index] = source;
            targets[index] = target;
            nextInput[index] = firstInput[target];
            firstInput[target] = index + 1;
            nextDependent[index] = firstDependent[source];
            firstDependent[source] = index + 1;
            inputCounts[target]++;
        }
        for (int index = 0; index < nodeCount; index++)
            ProgramSemantics.validateEdgeCounts(nodes.get(index), inputCounts[index]);

        PriorityQueue<String> ready = new PriorityQueue<>();
        int[] remaining = inputCounts.clone(), order = new int[nodeCount], instructionIndexes = new int[nodeCount];
        for (int index = 0; index < nodeCount; index++) if (remaining[index] == 0) ready.add(nodes.get(index).id());
        int count = 0;
        while (!ready.isEmpty()) {
            int current = nodeIndexes.get(ready.remove());
            order[count] = current;
            instructionIndexes[current] = count++;
            for (int link = firstDependent[current]; link != 0; link = nextDependent[link - 1]) {
                int dependent = targets[link - 1];
                if (--remaining[dependent] == 0) ready.add(nodes.get(dependent).id());
            }
        }
        if (count != nodeCount) throw new IllegalArgumentException("Cannot compile a cyclic program");

        Map<String, Integer> indexes = HashMap.newHashMap(nodeCount);
        List<TypedProgram.Instruction> instructions = new ArrayList<>(nodeCount);
        for (int index = 0; index < nodeCount; index++) {
            int nodeIndex = order[index];
            Program.Node node = nodes.get(nodeIndex);
            List<Integer> inputs = new ArrayList<>(inputCounts[nodeIndex]);
            for (int link = firstInput[nodeIndex]; link != 0; link = nextInput[link - 1])
                inputs.add(instructionIndexes[sources[link - 1]]);
            indexes.put(node.id(), index);
            instructions.add(new TypedProgram.Instruction(node.id(), node.operation(), node.inputType(), node.outputType(),
                    node.parameters(), inputs));
        }
        return new TypedProgram(instructions, indexes, program.maxInstructionsPerStep());
    }
}
