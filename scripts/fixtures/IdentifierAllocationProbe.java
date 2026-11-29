package dev.stargenesis.design;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;

/** Measures the packaged validators; run baseline and candidate in separate, alternating JVMs. */
public final class IdentifierAllocationProbe {
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        int warmupMs = Integer.parseInt(args[0]), sampleMs = Integer.parseInt(args[1]);
        if (warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid duration");
        String id = "genesis:blueprint", token = "node_12";
        String boundedId = "a".repeat(32) + ":" + "b".repeat(95), boundedToken = "a".repeat(64);
        Map<String, Runnable> operations = new LinkedHashMap<>();
        operations.put("designIdShort", () -> sink = new DesignId(id));
        operations.put("designIdLimit", () -> sink = new DesignId(boundedId));
        operations.put("tokenShort", () -> sink = Checks.token(token));
        operations.put("tokenLimit", () -> sink = Checks.token(boundedToken));
        var json = new ObjectMapper();
        var memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(json.writeValueAsString(Map.of("java", System.getProperty("java.version"),
                "warmup_ms", warmupMs, "sample_ms", sampleMs, "rounds", 5,
                "scope", "Successful bounded identifier validation; excludes serialization, I/O and server heap")));
        for (var entry : operations.entrySet()) {
            Runnable operation = entry.getValue();
            long deadline = System.nanoTime() + warmupMs * 1_000_000L;
            int warmed = 0;
            do { operation.run(); warmed++; } while (warmed < 10_000 || System.nanoTime() < deadline);
            for (int round = 0; round < 5; round++) {
                long before = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
                int iterations = 0;
                do { operation.run(); iterations++; }
                while (iterations < 10_000 || System.nanoTime() - start < sampleMs * 1_000_000L);
                long elapsed = System.nanoTime() - start, allocated = memory.getThreadAllocatedBytes(thread) - before;
                System.out.println(json.writeValueAsString(Map.of("operation", entry.getKey(), "round", round,
                        "warmup_iterations", warmed, "iterations", iterations, "elapsed_ns", elapsed,
                        "allocated_bytes", allocated, "ns_per_op", (double) elapsed / iterations,
                        "bytes_per_op", (double) allocated / iterations)));
            }
        }
    }
}
