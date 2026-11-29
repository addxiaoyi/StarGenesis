package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** Exercises the packaged SGPS codec without changing its production visibility. */
public final class PlayerStateAllocationProbe {
    private static final UUID OWNER = new UUID(0, 1);
    private static final String DOMAIN = "program";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile Object sink;
    private static final Method ENCODE, DECODE;
    static {
        try {
            ENCODE = PlayerStateFileStore.class.getDeclaredMethod("encode", UUID.class, String.class, Map.class);
            DECODE = PlayerStateFileStore.class.getDeclaredMethod("decode", byte[].class, UUID.class, String.class);
            ENCODE.setAccessible(true); DECODE.setAccessible(true);
        } catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "measure" -> measure(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]));
            default -> throw new IllegalArgumentException("measure FIELD_BYTES WARMUP_MS SAMPLE_MS | verify INPUT OUTPUT");
        }
    }

    private static Object invoke(Method method, Object... args) throws Exception {
        try { return method.invoke(null, args); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception exception) throw exception;
            throw failure;
        }
    }

    private static void measure(int fieldBytes, int warmupMs, int sampleMs) throws Exception {
        if (fieldBytes < 1 || fieldBytes > PlayerStateFileStore.MAX_FIELD_BYTES
                || warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid probe budget");
        byte[] field = new byte[fieldBytes];
        for (int i = 0; i < field.length; i++) field[i] = (byte) (i * 31 + 7);
        Map<String, byte[]> fields = Map.of("draft", field, "saved", field.clone());
        byte[] encoded = (byte[]) invoke(ENCODE, OWNER, DOMAIN, fields);
        var operations = new LinkedHashMap<String, Operation>();
        operations.put("encode", () -> sink = invoke(ENCODE, OWNER, DOMAIN, fields));
        operations.put("decode", () -> sink = invoke(DECODE, encoded, OWNER, DOMAIN));
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"),
                "field_bytes", fieldBytes, "record_bytes", encoded.length, "record_sha256", hash(encoded),
                "warmup_ms", warmupMs, "sample_ms", sampleMs, "rounds", 5,
                "scope", "In-memory codec only; excludes files, durability barriers, workers and Minecraft")));
        for (var entry : operations.entrySet()) {
            Operation operation = entry.getValue();
            long deadline = System.nanoTime() + warmupMs * 1_000_000L;
            int warmed = 0;
            do { operation.run(); warmed++; } while (warmed < 500 || System.nanoTime() < deadline);
            for (int round = 0; round < 5; round++) {
                long before = memory.getThreadAllocatedBytes(thread), start = System.nanoTime();
                int iterations = 0;
                do { operation.run(); iterations++; }
                while (iterations < 100 || System.nanoTime() - start < sampleMs * 1_000_000L);
                long elapsed = System.nanoTime() - start, allocated = memory.getThreadAllocatedBytes(thread) - before;
                System.out.println(JSON.writeValueAsString(Map.of("operation", entry.getKey(), "round", round,
                        "warmup_iterations", warmed, "iterations", iterations, "elapsed_ns", elapsed,
                        "allocated_bytes", allocated, "ns_per_op", (double) elapsed / iterations,
                        "bytes_per_op", (double) allocated / iterations)));
            }
        }
    }

    private static void verify(Path input, Path output) throws Exception {
        Files.createDirectory(output);
        var results = new TreeMap<String, Object>();
        for (var test : JSON.readTree(Files.readString(input.resolve("cases.json")))) {
            String name = test.path("name").asText();
            String domain = test.path("domain").isNull() ? null : test.path("domain").asText();
            UUID owner = test.path("owner").isNull() ? null : UUID.fromString(test.path("owner").asText());
            var result = new TreeMap<String, Object>();
            try {
                if (test.path("operation").asText().equals("encode")) {
                    Map<String, byte[]> fields = new LinkedHashMap<>();
                    for (var entry : test.path("fields")) {
                        String key = entry.path("key").isNull() ? null : entry.path("key").asText();
                        byte[] bytes = entry.path("file").isNull() ? null : Files.readAllBytes(input.resolve(entry.path("file").asText()));
                        fields.put(key, bytes);
                    }
                    byte[] encoded = (byte[]) invoke(ENCODE, owner, domain, fields);
                    Files.write(output.resolve(name + ".state"), encoded);
                    result.put("sha256", hash(encoded)); result.put("bytes", encoded.length);
                } else {
                    byte[] encoded = Files.readAllBytes(input.resolve(test.path("file").asText()));
                    @SuppressWarnings("unchecked")
                    Map<String, byte[]> fields = (Map<String, byte[]>) invoke(DECODE, encoded, owner, domain);
                    var decoded = new TreeMap<String, Object>();
                    for (var entry : fields.entrySet()) decoded.put(entry.getKey(), Map.of("bytes", entry.getValue().length,
                            "sha256", hash(entry.getValue())));
                    result.put("fields", decoded);
                    // Returned values must not alias the caller's encoded buffer or another decode.
                    if (!fields.isEmpty()) {
                        var first = fields.entrySet().iterator().next(); first.getValue()[0] ^= 1;
                        @SuppressWarnings("unchecked")
                        var again = (Map<String, byte[]>) invoke(DECODE, encoded, owner, domain);
                        if (Arrays.equals(first.getValue(), again.get(first.getKey()))) throw new AssertionError("Aliased field");
                    }
                }
                result.put("accepted", true);
            } catch (Exception expected) {
                result.put("accepted", false); result.put("exception", expected.getClass().getName());
                result.put("message", expected.getMessage());
            }
            if (test.path("accepted").asBoolean() != Boolean.TRUE.equals(result.get("accepted")))
                throw new AssertionError("Unexpected result: " + name + " " + result);
            results.put(name, result);
        }
        Files.writeString(output.resolve("results.json"), JSON.writeValueAsString(results) + "\n");
        System.out.println("Verified " + results.size() + " cases");
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    @FunctionalInterface private interface Operation { void run() throws Exception; }
}
