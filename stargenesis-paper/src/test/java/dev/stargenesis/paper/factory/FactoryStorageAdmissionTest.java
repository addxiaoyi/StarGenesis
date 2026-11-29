package dev.stargenesis.paper.factory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.stargenesis.sim.FactoryAction;
import dev.stargenesis.sim.FactoryConfig;
import dev.stargenesis.sim.FactoryInput;
import dev.stargenesis.sim.FactoryReplay;
import dev.stargenesis.sim.FactoryWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FactoryStorageAdmissionTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<UUID> PLAYERS = players(1);
    private static final FactoryConfig SHORT = new FactoryConfig(100, 16, 16, 1, 1, 2, 1, 0, 128);
    @TempDir Path directory;

    @Test void startRejectsCatalogWithoutFutureCapacityAndPreservesHistoricalSelection() throws Exception {
        var persistence = new FactoryPersistence(directory);
        var initial = initial(1, FactoryConfig.defaults());
        var history = fillHistory(persistence, FactoryPersistence.MAX_CATALOG_BYTES - encoded(initial).length);
        persistence.saveOrganizations(partners());
        var service = new FactoryService(persistence);
        service.select(PLAYERS.getFirst(), history.getFirst().matchId());
        var before = hashes();

        IOException failure = assertThrows(IOException.class,
                () -> service.start(PLAYERS.getFirst(), 42, Set.copyOf(PLAYERS)));

        assertTrue(failure.getMessage().contains("64 MiB"));
        assertEquals(before, hashes());
        assertEquals(history.getFirst(), service.current(PLAYERS.getFirst()));
        assertEquals(partners(), new FactoryPersistence(directory).loadOrganizations());
        assertEquals(8, persistence.catalog().size());
        service.prune(history.getLast().matchId(), true);
        var retried = service.start(PLAYERS.getFirst(), 42, Set.copyOf(PLAYERS));
        assertEquals(retried, service.current(PLAYERS.getFirst()));
        assertEquals(retried, new FactoryService(new FactoryPersistence(directory)).current(PLAYERS.getFirst()));
        assertEquals(8, persistence.catalog().size());
    }

    @Test void unreservedExistingMatchRemainsReadableAndFailedSavePreservesExactBytes() throws Exception {
        var persistence = new FactoryPersistence(directory);
        var initial = initial(1, FactoryConfig.defaults());
        fillHistory(persistence, FactoryPersistence.MAX_CATALOG_BYTES - encoded(initial).length);
        // Low-level save remains available for legacy/imported matches that predate admission.
        persistence.save(initial);
        assertEquals(FactoryPersistence.MAX_CATALOG_BYTES, catalogBytes());
        var before = hashes();
        var service = new FactoryService(new FactoryPersistence(directory));
        service.select(PLAYERS.getFirst(), initial.matchId());
        IOException failure = assertThrows(IOException.class,
                () -> service.act(PLAYERS.getFirst(), FactoryAction.pass(PLAYERS.getFirst())));
        assertTrue(failure.getMessage().contains("64 MiB"));
        assertEquals(before, hashes());
        assertEquals(initial, service.current(PLAYERS.getFirst()));
        assertEquals(initial, new FactoryPersistence(directory).load(initial.matchId()).orElseThrow());
        System.out.println("P6_STORAGE unreservedInitialBytes=" + encoded(initial).length
                + " catalogBytes=" + catalogBytes() + " rejectedNextTick=1");
    }

    @ParameterizedTest
    @CsvSource({"false,0", "false,500", "false,1000", "true,0", "true,500", "true,1000"})
    void maximumRunsFitTheReservationThroughBidsOrdersFaultsAndRecovery(boolean legacy, int faultPermille) throws Exception {
        var persistence = new FactoryPersistence(directory);
        var config = new FactoryConfig(100_000, 128, 128, 16, 16, 200, 64, faultPermille, 100_000);
        try (var world = world(1, PLAYERS, config, legacy)) {
            var bound = FactoryMatchStorageBudget.estimate(world.replay(), MAPPER);
            assertTrue(bound.maxBytes() < FactoryPersistence.MAX_FILE_BYTES);
            persistence.create(world.replay());
            var types = new java.util.HashSet<String>();
            long eventCount = 0;
            for (int tick = 0; tick < config.maxTicks(); tick++) {
                FactoryAction action;
                if (tick < config.auctionCloseTick()) {
                    action = new FactoryAction(PLAYERS.get(tick % 2 == 0 ? 0 : 2), FactoryAction.Type.BID,
                            "ore_1", tick == 0 ? 100_000 : 90_000 + tick);
                } else if (tick < config.auctionCloseTick() + config.maxOrders()) {
                    String id = "o".repeat(38) + String.format(java.util.Locale.ROOT, "%02d", tick - config.auctionCloseTick());
                    action = new FactoryAction(PLAYERS.get(2), FactoryAction.Type.PLACE_ORDER, id, faultPermille == 1000 ? 4 : 1);
                } else action = FactoryAction.pass(PLAYERS.getFirst());
                var result = world.step(new FactoryInput(tick, action));
                eventCount += result.events().size();
                for (var event : result.events()) {
                    types.add(event.type());
                    assertTrue(MAPPER.writeValueAsBytes(event).length + 1 <= bound.eventBytes(), event.type());
                }
                var frame = world.replay().frames().getLast();
                var skeleton = new FactoryReplay.Frame(frame.input(), frame.stateHash(), List.of(), frame.eventHash());
                assertTrue(MAPPER.writeValueAsBytes(skeleton).length + 1 <= bound.frameBytes());
                if (tick % 16 == 15 || result.terminal()) {
                    var replay = world.replay();
                    assertTrue(encoded(replay).length <= bound.maxBytes());
                    persistence.save(replay);
                    assertEquals(replay, new FactoryPersistence(directory).load(replay.matchId()).orElseThrow());
                }
            }
            assertTrue(eventCount <= bound.eventCount());
            assertTrue(types.containsAll(Set.of("factory.bid_released", "factory.bid_refunded", "factory.auction_paid",
                    "factory.auction_delivered", "factory.auction_settled", "factory.order_started", "factory.seat_passed")));
            assertEquals(64, world.view().completedOrders() + world.view().recoveredOrders());
            if (faultPermille == 0) assertEquals(64, world.view().completedOrders());
            else assertTrue(types.containsAll(Set.of("factory.order_partial_production", "factory.order_fault_detected",
                    "factory.compensation_consumed_ore_refunded", "factory.compensation_ore_refunded",
                    "factory.compensation_credits_refunded", "factory.compensation_parts_released", "factory.compensation_completed")));
            if (faultPermille == 1000) assertEquals(64, world.view().recoveredOrders());
            else assertTrue(types.contains("factory.order_completed"));
            try (var restored = FactoryWorld.restore(persistence.load(world.matchId()).orElseThrow())) {
                assertEquals(world.view(), restored.view());
                assertTrue(restored.view().terminal());
            }
            if (legacy) assertFalse(MAPPER.readTree(Files.readAllBytes(file(world.replay()))).path("replay").has("runId"));
            System.out.println("P6_STORAGE engine=" + world.replay().engineVersion() + " faultPermille=" + faultPermille
                    + " ticks=" + world.tick() + " orders=64 actualBytes=" + Files.size(file(world.replay()))
                    + " reservedBytes=" + bound.maxBytes() + " events=" + eventCount + " boundedEvents=" + bound.eventCount());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activeReservationsSurviveRestartAndTerminalHistoryReleasesOnlyUnusedSpace(boolean legacy) throws Exception {
        var persistence = new FactoryPersistence(directory);
        FactoryReplay first, terminal;
        try (var world = world(1, players(10), FactoryConfig.defaults(), legacy)) {
            first = world.replay();
            while (!world.view().terminal()) world.step(new FactoryInput(world.tick(), FactoryAction.pass(world.participants().getFirst())));
            terminal = world.replay();
        }
        var second = initial(2, FactoryConfig.defaults());
        var third = initial(3, FactoryConfig.defaults());
        long firstBound = FactoryMatchStorageBudget.estimate(first, MAPPER).maxBytes();
        long nextBound = FactoryMatchStorageBudget.estimate(second, MAPPER).maxBytes();
        long terminalBytes = encoded(terminal).length;
        assertTrue(terminalBytes < Math.min(firstBound, nextBound));
        // After the first finishes, two current-engine reservations plus its exact terminal bytes must fit.
        fillHistory(persistence, FactoryPersistence.MAX_CATALOG_BYTES - 2 * nextBound - terminalBytes);
        // Legacy active games can already exist when the admission-aware implementation loads the directory.
        if (legacy) persistence.save(first); else persistence.create(first);
        persistence.create(second);
        var before = hashes();
        assertThrows(IOException.class, () -> persistence.create(third));
        var restarted = new FactoryPersistence(directory);
        assertThrows(IOException.class, () -> restarted.create(third));
        assertEquals(before, hashes());
        try (var finishing = FactoryWorld.restore(restarted.load(first.matchId()).orElseThrow())) {
            while (!finishing.view().terminal()) {
                finishing.step(new FactoryInput(finishing.tick(), FactoryAction.pass(finishing.participants().getFirst())));
                restarted.save(finishing.replay());
            }
            assertEquals(terminal, restarted.load(first.matchId()).orElseThrow());
        }
        assertEquals(terminalBytes, Files.size(file(terminal)));
        // Removing just the unused reservation leaves enough for exactly one more new match.
        new FactoryPersistence(directory).create(third);
        assertEquals(third, restarted.load(third.matchId()).orElseThrow());
        assertThrows(IOException.class, () -> restarted.create(initial(4, FactoryConfig.defaults())));
        assertEquals(first.schemaVersion(), restarted.load(first.matchId()).orElseThrow().schemaVersion());
    }

    @Test void oneByteShortRejectsButExactReservationAllowsEveryDefaultCheckpoint() throws Exception {
        var persistence = new FactoryPersistence(directory);
        var initial = initial(1, FactoryConfig.defaults());
        long bound = FactoryMatchStorageBudget.estimate(initial, MAPPER).maxBytes();
        var history = fillHistory(persistence, FactoryPersistence.MAX_CATALOG_BYTES - bound + 1);
        var before = hashes();
        assertThrows(IOException.class, () -> persistence.create(initial));
        assertEquals(before, hashes());
        Path padded = file(history.getLast());
        try (var channel = java.nio.channels.FileChannel.open(padded, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(padded) - 1); // Remove one legal trailing space from the test fixture.
        }
        assertEquals(history.getLast(), persistence.load(history.getLast().matchId()).orElseThrow());
        var retained = hashes();
        persistence.create(initial);
        try (var world = FactoryWorld.restore(initial)) {
            while (!world.view().terminal()) {
                world.step(new FactoryInput(world.tick(), FactoryAction.pass(PLAYERS.getFirst())));
                persistence.save(world.replay());
                assertEquals(world.replay(), persistence.load(world.matchId()).orElseThrow());
                assertTrue(catalogBytes() <= FactoryPersistence.MAX_CATALOG_BYTES);
            }
            assertTrue(world.replay().frames().stream().flatMap(frame -> frame.events().stream())
                    .anyMatch(event -> event.type().equals("factory.auction_no_sale")));
        }
        var after = new LinkedHashMap<>(hashes());
        after.remove(file(initial).getFileName().toString());
        assertEquals(retained, after);
        System.out.println("P6_STORAGE defaultReservedBytes=" + bound + " exactBoundary=true checkpoints=100");
    }

    @Test void createRejectsExistingIdentityAndNonemptyReplayWithoutWriting() throws Exception {
        var persistence = new FactoryPersistence(directory);
        var initial = initial(1, FactoryConfig.defaults());
        persistence.create(initial);
        var before = hashes();
        assertThrows(IOException.class, () -> persistence.create(initial));
        try (var world = FactoryWorld.restore(initial(2, FactoryConfig.defaults()))) {
            world.step(new FactoryInput(0, FactoryAction.pass(PLAYERS.getFirst())));
            assertThrows(IOException.class, () -> persistence.create(world.replay()));
            assertTrue(persistence.load(world.matchId()).isEmpty());
        }
        assertEquals(before, hashes());
    }

    private List<FactoryReplay> fillHistory(FactoryPersistence persistence, long totalBytes) throws Exception {
        var histories = new java.util.ArrayList<FactoryReplay>();
        long remaining = totalBytes;
        for (int i = 0; i < 8; i++) {
            try (var world = new FactoryWorld(new UUID(100, i), PLAYERS, 42, SHORT)) {
                while (!world.view().terminal()) world.step(new FactoryInput(world.tick(), FactoryAction.pass(PLAYERS.getFirst())));
                FactoryReplay replay = world.replay();
                persistence.save(replay);
                histories.add(replay);
                long targetBytes = Math.min(remaining, FactoryPersistence.MAX_FILE_BYTES);
                Path file = file(replay);
                long padding = targetBytes - Files.size(file);
                assertTrue(padding >= 0);
                byte[] spaces = new byte[8192];
                Arrays.fill(spaces, (byte) ' ');
                try (var output = Files.newOutputStream(file, StandardOpenOption.APPEND)) {
                    while (padding > 0) {
                        int count = (int) Math.min(spaces.length, padding);
                        output.write(spaces, 0, count);
                        padding -= count;
                    }
                }
                remaining -= targetBytes;
                assertEquals(replay, persistence.load(replay.matchId()).orElseThrow());
            }
        }
        assertEquals(0, remaining);
        assertEquals(totalBytes, catalogBytes());
        return List.copyOf(histories);
    }

    private long catalogBytes() throws IOException {
        try (var files = Files.list(directory)) {
            long bytes = 0;
            for (Path file : files.filter(path -> path.toString().endsWith(".factory.json")).toList()) bytes += Files.size(file);
            return bytes;
        }
    }

    private Map<String, String> hashes() throws Exception {
        Map<String, String> hashes = new LinkedHashMap<>();
        try (var files = Files.list(directory)) {
            for (Path path : files.sorted().toList()) {
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                try (var input = Files.newInputStream(path)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
                }
                hashes.put(path.getFileName().toString(), java.util.HexFormat.of().formatHex(hash.digest()));
            }
        }
        return Map.copyOf(hashes);
    }

    private Path file(FactoryReplay replay) { return directory.resolve(replay.matchId() + ".factory.json"); }

    private static FactoryReplay initial(int run, FactoryConfig config) {
        try (var world = new FactoryWorld(new UUID(0, run), PLAYERS, 42, config)) { return world.replay(); }
    }

    private static FactoryWorld world(int run, List<UUID> players, FactoryConfig config, boolean legacy) {
        return legacy ? new FactoryWorld(FactoryWorld.matchIdFor(players), players, Long.MIN_VALUE, config)
                : new FactoryWorld(new UUID(0, run), players, Long.MIN_VALUE, config);
    }

    private static byte[] encoded(FactoryReplay replay) throws IOException {
        ObjectNode document = MAPPER.valueToTree(new FactoryPersistence.MatchReplay(1, replay));
        if (replay.schemaVersion() == 1) ((ObjectNode) document.path("replay")).remove("runId");
        return MAPPER.writeValueAsBytes(document);
    }

    private static List<UUID> players(int start) {
        return IntStream.range(start, start + 4).mapToObj(i -> new UUID(0, i)).toList();
    }

    private static Map<UUID, UUID> partners() {
        return Map.of(PLAYERS.get(0), PLAYERS.get(1), PLAYERS.get(1), PLAYERS.get(0),
                PLAYERS.get(2), PLAYERS.get(3), PLAYERS.get(3), PLAYERS.get(2));
    }
}
