package dev.stargenesis.paper;

import dev.stargenesis.internal.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Paced concurrent SGPS transactions using actual file and directory durability barriers. */
public final class PlayerStateEnduranceProbe {
    private static final String[] DOMAINS = {"program", "blueprint", "laboratory", "ecology", "arena", "protocol-inbox"};
    private static final int[] SIZES = {256, 4096, 16384, 65536, 262144, 1048576};
    private static final int ROUNDS = 120;
    private static final long INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]); Files.createDirectory(directory);
        var store = new PlayerStateFileStore(directory);
        var ready = new CountDownLatch(DOMAINS.length);
        var start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        long began = System.nanoTime();
        try (var workers = Executors.newFixedThreadPool(DOMAINS.length)) {
            for (int index = 0; index < DOMAINS.length; index++) {
                int domain = index;
                futures.add(workers.submit(() -> {
                    ready.countDown(); start.await();
                    long epoch = System.nanoTime(); List<Long> times = new ArrayList<>();
                    for (int round = 0; round < ROUNDS; round++) {
                        long deadline = epoch + round * INTERVAL;
                        while (System.nanoTime() < deadline) LockSupport.parkNanos(deadline - System.nanoTime());
                        for (int actor = 1; actor <= 4; actor++) {
                            UUID owner = new UUID(0, actor); long before = System.nanoTime();
                            var prior = store.load(owner, DOMAINS[domain]);
                            if (round == 0) {
                                if (prior.isPresent()) throw new AssertionError("Unexpected existing state");
                            } else check(prior.orElseThrow(), domain, actor, round - 1);
                            int savedRound = round - round % 4;
                            store.save(owner, DOMAINS[domain], Map.of("draft", value(domain, actor, round),
                                    "saved", value(domain, actor, savedRound)));
                            times.add(System.nanoTime() - before);
                        }
                    }
                    return Map.of("domain", DOMAINS[domain], "field_bytes", SIZES[domain], "actors", 4,
                            "rounds", ROUNDS, "transaction_ns", times, "elapsed_ns", System.nanoTime() - epoch);
                }));
            }
            if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("Workers did not start");
            start.countDown();
            var results = new ArrayList<Map<String, Object>>();
            for (var future : futures) results.add(future.get(180, TimeUnit.SECONDS));
            // Recreate the authority, then independently read each player's final committed record.
            var reopened = new PlayerStateFileStore(directory);
            for (int domain = 0; domain < DOMAINS.length; domain++)
                for (int actor = 1; actor <= 4; actor++)
                    check(reopened.load(new UUID(0, actor), DOMAINS[domain]).orElseThrow(), domain, actor, ROUNDS - 1);
            var result = Map.of("passed", true, "java", System.getProperty("java.version"), "domains", results,
                    "writes", ROUNDS * 4 * DOMAINS.length, "loads", (ROUNDS + 1) * 4 * DOMAINS.length,
                    "elapsed_ns", System.nanoTime() - began,
                    "scope", "Six file-store threads, four synthetic owners, 120 paced rounds; no player worker, Minecraft or target-hardware performance gate");
            Files.writeString(directory.resolve("result.json"), new ObjectMapper().writeValueAsString(result) + "\n");
            System.out.println("Verified " + result.get("writes") + " durable writes and " + result.get("loads") + " reads");
        }
    }

    private static byte[] value(int domain, int actor, int round) {
        byte[] bytes = new byte[SIZES[domain]];
        Arrays.fill(bytes, (byte) (domain * 17 + actor * 7 + round));
        ByteBuffer.wrap(bytes).putInt(domain).putInt(actor).putInt(round);
        return bytes;
    }

    private static void check(Map<String, byte[]> fields, int domain, int actor, int round) {
        if (!fields.keySet().equals(Set.of("draft", "saved"))
                || !Arrays.equals(fields.get("draft"), value(domain, actor, round))
                || !Arrays.equals(fields.get("saved"), value(domain, actor, round - round % 4)))
            throw new AssertionError("Wrong committed state: " + DOMAINS[domain] + " " + actor + " " + round);
    }
}
