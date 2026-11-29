package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.internal.jackson.databind.ObjectMapper;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Packaged player-state reads with real files and directory barriers; no Minecraft scheduler. */
public final class PlayerStateLoadProbe {
    private static final UUID OWNER = new UUID(0, 1);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[1]); Files.createDirectory(directory);
        switch (args[0]) {
            case "verify" -> verify(directory);
            case "measure" -> measure(directory, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]));
            default -> throw new IllegalArgumentException("verify DIRECTORY | measure DIRECTORY FIELDS WARMUP_MS SAMPLE_MS");
        }
    }

    private static NamespacedKey[] keys(int count) {
        if (count < 1 || count > 8) throw new IllegalArgumentException("Invalid field count");
        var keys = new NamespacedKey[count];
        for (int index = 0; index < count; index++) keys[index] = new NamespacedKey("stargenesis", "field-" + index);
        return keys;
    }

    private static Map<String, byte[]> fields(int count, int mask) {
        Map<String, byte[]> fields = new LinkedHashMap<>();
        for (int index = count - 1; index >= 0; index--) {
            if ((mask & (1 << index)) == 0) continue;
            byte[] value = new byte[256];
            for (int offset = 0; offset < value.length; offset++) value[offset] = (byte) (index * 7 + offset * 31);
            fields.put("field-" + index, value);
        }
        return fields;
    }

    private static Player player(Map<NamespacedKey, byte[]> legacy, AtomicInteger reads) {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(PlayerStateLoadProbe.class.getClassLoader(),
                new Class<?>[] {PersistentDataContainer.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("get")) throw new AssertionError("Unexpected PDC access " + method.getName());
                    reads.incrementAndGet();
                    byte[] value = legacy.get(args[0]); return value == null ? null : value.clone();
                });
        return (Player) Proxy.newProxyInstance(PlayerStateLoadProbe.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> OWNER;
                    case "getPersistentDataContainer" -> pdc;
                    default -> throw new AssertionError("Unexpected player access " + method.getName());
                });
    }

    private static void verify(Path directory) throws Exception {
        Map<String, Object> results = new TreeMap<>();
        for (int count : new int[] {1, 2, 8}) {
            Path data = directory.resolve("data-" + count); Files.createDirectory(data);
            var writes = new AtomicInteger(); var barriers = new AtomicInteger(); var legacyReads = new AtomicInteger();
            var files = new PlayerStateFileStore(data, (temporary, target) -> {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                writes.incrementAndGet();
            }, path -> { PlayerStateFileStore.forceDirectory(path); barriers.incrementAndGet(); });
            var keys = keys(count); var store = new PlayerStateStore(files, "program", keys);
            Map<NamespacedKey, byte[]> legacy = new HashMap<>();
            for (var key : keys) legacy.put(key, new byte[] {99});
            Player player = player(legacy, legacyReads);
            var snapshot = store.capture(player, 256);
            Path file = files.path(OWNER, "program");
            for (int mask = 0; mask < (1 << count); mask++) {
                Map<String, byte[]> expected = fields(count, mask);
                files.save(OWNER, "program", expected);
                byte[] before = Files.readAllBytes(file);
                int saved = writes.get(), pdc = legacyReads.get(), forced = barriers.get();
                require(Arrays.equals(expected.get("field-0"), store.get(player, keys[0])));
                require(Arrays.equals(expected.get("field-0"), store.get(snapshot, keys[0], (value, owner) -> value)));
                var all = store.get(snapshot); sameFields(expected, all);
                for (byte[] value : all.values()) value[0] ^= 1;
                sameFields(expected, store.get(snapshot));
                require(writes.get() == saved && legacyReads.get() == pdc);
                require(barriers.get() > forced && Arrays.equals(before, Files.readAllBytes(file)));
                String name = "fields-" + count + "-" + mask;
                Files.write(directory.resolve(name + ".state"), before);
                results.put(name, Map.of("field_count", expected.size(), "file_sha256", hash(before),
                        "barriers", barriers.get() - forced, "writes", writes.get() - saved, "legacy_reads", legacyReads.get() - pdc));
            }
            files.save(OWNER, "program", Map.of("field-0", new byte[] {1}, "unknown", new byte[] {2}));
            byte[] unknown = Files.readAllBytes(file); int saved = writes.get(), pdc = legacyReads.get();
            rejected(results, "unknown-player-" + count, () -> store.get(player, keys[0]));
            rejected(results, "unknown-snapshot-" + count, () -> store.get(snapshot));
            rejected(results, "unknown-update-" + count, () -> store.set(player, keys[0], new byte[] {3}));
            rejected(results, "unknown-set-" + count, () -> store.set(snapshot, Map.of("unknown", new byte[] {3})));
            rejected(results, "other-namespace-" + count, () -> store.get(player, new NamespacedKey("other", "field-0")));
            var other = new PlayerStateStore(files, "other", keys);
            rejected(results, "other-store-" + count, () -> other.get(snapshot));
            require(writes.get() == saved && legacyReads.get() == pdc && Arrays.equals(unknown, Files.readAllBytes(file)));
            byte[] corrupt = unknown.clone(); corrupt[corrupt.length - 1] ^= 1; Files.write(file, corrupt);
            rejected(results, "corrupt-" + count, () -> store.get(snapshot));
            require(Arrays.equals(corrupt, Files.readAllBytes(file)) && legacyReads.get() == pdc);

            var migration = new PlayerStateStore(files, "legacy", keys);
            var captured = migration.capture(player, 256);
            legacy.replaceAll((key, value) -> new byte[] {88});
            Map<String, byte[]> imported = migration.get(captured);
            require(imported.size() == count && imported.values().stream().allMatch(value -> Arrays.equals(value, new byte[] {99})));
            saved = writes.get(); sameFields(imported, migration.get(captured)); require(writes.get() == saved);
            byte[] migrated = Files.readAllBytes(files.path(OWNER, "legacy"));
            Files.write(directory.resolve("migration-" + count + ".state"), migrated);
            results.put("migration-" + count, Map.of("field_count", count, "file_sha256", hash(migrated)));
        }
        Files.writeString(directory.resolve("results.json"), JSON.writeValueAsString(results) + "\n");
        System.out.println("Verified " + results.size() + " cases");
    }

    private static void measure(Path directory, int count, int warmupMs, int sampleMs) throws Exception {
        if (warmupMs < 100 || warmupMs > 10_000 || sampleMs < 100 || sampleMs > 10_000)
            throw new IllegalArgumentException("Invalid measurement duration");
        var files = new PlayerStateFileStore(directory);
        var keys = keys(count); var store = new PlayerStateStore(files, "program", keys);
        files.save(OWNER, "program", fields(count, (1 << count) - 1));
        var reads = new AtomicInteger(); var player = player(Map.of(), reads); var snapshot = store.capture(player, 256);
        int captures = reads.get(); byte[] initial = Files.readAllBytes(files.path(OWNER, "program"));
        var operations = new LinkedHashMap<String, Operation>();
        operations.put("read-player", () -> sink = store.get(player, keys[0]));
        operations.put("read-snapshot", () -> sink = store.get(snapshot, keys[0], (value, owner) -> value));
        operations.put("read-all", () -> sink = store.get(snapshot));
        var memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        require(memory.isThreadAllocatedMemorySupported()); memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.println(JSON.writeValueAsString(Map.of("java", System.getProperty("java.version"), "fields", count,
                "field_bytes", 256, "record_sha256", hash(initial), "record_bytes", initial.length,
                "warmup_ms", warmupMs, "sample_ms", sampleMs, "rounds", 5,
                "scope", "Actual file reads and directory barriers on shared host; excludes worker scheduling and Minecraft")));
        for (var entry : operations.entrySet()) {
            long until = System.nanoTime() + warmupMs * 1_000_000L; int warmed = 0;
            do { entry.getValue().run(); warmed++; } while (warmed < 20 || System.nanoTime() < until);
            for (int round = 0; round < 5; round++) {
                long allocatedBefore = memory.getThreadAllocatedBytes(thread), start = System.nanoTime(); int iterations = 0;
                do { entry.getValue().run(); iterations++; }
                while (iterations < 20 || System.nanoTime() - start < sampleMs * 1_000_000L);
                long elapsed = System.nanoTime() - start, allocated = memory.getThreadAllocatedBytes(thread) - allocatedBefore;
                System.out.println(JSON.writeValueAsString(Map.of("operation", entry.getKey(), "round", round,
                        "warmup_iterations", warmed, "iterations", iterations, "elapsed_ns", elapsed,
                        "allocated_bytes", allocated, "ns_per_op", (double) elapsed / iterations,
                        "bytes_per_op", (double) allocated / iterations)));
            }
        }
        require(reads.get() == captures && Arrays.equals(initial, Files.readAllBytes(files.path(OWNER, "program"))));
        System.out.println(JSON.writeValueAsString(Map.of("verified_file_unchanged", true, "legacy_reads_during_measurement", 0)));
    }

    private static void sameFields(Map<String, byte[]> expected, Map<String, byte[]> actual) {
        require(expected.keySet().equals(actual.keySet()));
        for (String key : expected.keySet()) require(Arrays.equals(expected.get(key), actual.get(key)));
    }
    private static void rejected(Map<String, Object> results, String name, Operation operation) throws Exception {
        try { operation.run(); throw new AssertionError("Expected rejection " + name); }
        catch (IllegalArgumentException | PlayerStateStore.UnavailableException expected) {
            List<String> causes = new ArrayList<>();
            for (Throwable failure = expected; failure != null; failure = failure.getCause())
                causes.add(failure.getClass().getName() + ": " + failure.getMessage());
            results.put(name, Map.of("accepted", false, "causes", causes));
        }
    }
    private static void require(boolean condition) { if (!condition) throw new AssertionError("Probe invariant failed"); }
    private static String hash(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
    @FunctionalInterface private interface Operation { void run() throws Exception; }
}
