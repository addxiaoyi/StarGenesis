package dev.stargenesis.paper;

import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.paper.lab.LabPersistence;
import dev.stargenesis.sim.ResourceSandboxWorld;
import dev.stargenesis.sim.SandboxConfig;
import dev.stargenesis.sim.SandboxView;
import dev.stargenesis.sim.Terrain;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** All default terrain/order combinations; custom budgets and imported histories are separate contracts. */
class LabDefaultCapacityTest {
    @TempDir Path directory;

    @ParameterizedTest(name = "agents={0}, gap={1}, order={2}")
    @MethodSource("layouts")
    void defaultRunsPersistEveryCheckpointAndRecoverTheirTerminalHistory(
            int agents, int gap, String order, String worldId, long seed) throws Exception {
        UUID owner = new UUID(0, 1);
        var store = new LabPersistence(directory);
        long maximumBytes = 0;
        int checkpoints = 0;
        try (var world = new ResourceSandboxWorld(worldId, seed, SandboxConfig.defaults().withAgentCount(agents))) {
            assertEquals("genesis-sandbox/1", world.snapshot().engineVersion());
            assertEquals(gap, gap(world.view()));
            assertEquals(order, order(world.view()));
            assertEquals(40, worldId.length()); // The command host uses "lab-" plus a UUID.
            assertEquals(20, Long.toString(seed).length()); // Largest serialized seed width.
            store.saveEvidence(owner, world.snapshot());
            maximumBytes = Files.size(directory.resolve(owner + ".lab.json"));
            checkpoints++;
            while (true) {
                var result = world.step(new StepInput(world.tick(), List.of()));
                if (world.tick() % 100 == 0 || result.terminal()) {
                    store.saveEvidence(owner, world.snapshot());
                    long bytes = Files.size(directory.resolve(owner + ".lab.json"));
                    assertTrue(bytes > 0 && bytes <= LabPersistence.MAX_FILE_BYTES);
                    maximumBytes = Math.max(maximumBytes, bytes);
                    checkpoints++;
                }
                if (result.terminal()) break;
            }
            assertTrue(world.tick() <= 2400);
            assertTrue(checkpoints > 1);
            var reopened = new LabPersistence(directory);
            // Both real readers validate the full replay before returning a view of the same evidence file.
            assertEquals(world.snapshot(), reopened.loadSnapshot(owner).orElseThrow());
            assertEquals(world.replayLog(), reopened.loadReplay(owner).orElseThrow());
            System.out.printf("P1 default capacity: agents=%d gap=%d order=%s world=%s seed=%d ticks=%d reason=%s checkpoints=%d maximumBytes=%d%n",
                    agents, gap, order, worldId, seed, world.tick(), world.view().reason(), checkpoints, maximumBytes);
        }
    }

    static Stream<Arguments> layouts() {
        var seeds = new TreeMap<Integer, Long>();
        for (long index = 0; index < 1024 && seeds.size() < 3; index++) {
            long seed = Long.MIN_VALUE + index;
            try (var world = new ResourceSandboxWorld("lab-" + new UUID(0, 0), seed, SandboxConfig.defaults())) {
                seeds.putIfAbsent(gap(world.view()), seed);
            }
        }
        assertEquals(java.util.Set.of(1, 2, 3), seeds.keySet());
        var cases = new ArrayList<Arguments>();
        int[] permutations = {0, 1, 2, 6, 24};
        for (int agents = 1; agents <= 4; agents++) {
            var worlds = new TreeMap<String, String>();
            java.util.Set<String> positions = null;
            for (long index = 0; index < 4096 && worlds.size() < permutations[agents]; index++) {
                String worldId = "lab-" + new UUID(0, index);
                try (var world = new ResourceSandboxWorld(worldId, 0, SandboxConfig.defaults().withAgentCount(agents))) {
                    var actualPositions = world.view().agents().stream().map(a -> a.position().toString()).collect(java.util.stream.Collectors.toSet());
                    assertEquals(agents, actualPositions.size());
                    if (positions == null) positions = actualPositions;
                    else assertEquals(positions, actualPositions);
                    worlds.putIfAbsent(order(world.view()), worldId);
                }
            }
            assertEquals(permutations[agents], worlds.size());
            for (Map.Entry<Integer, Long> seed : seeds.entrySet())
                for (Map.Entry<String, String> world : worlds.entrySet())
                    cases.add(Arguments.of(agents, seed.getKey(), world.getKey(), world.getValue(), seed.getValue()));
        }
        assertEquals(99, cases.size());
        return cases.stream();
    }

    private static int gap(SandboxView view) {
        assertEquals(9, view.width());
        assertEquals(5, view.height());
        var openings = IntStream.range(0, view.height())
                .filter(y -> view.terrain().get(y * view.width() + view.width() / 2) != Terrain.BLOCKED).boxed().toList();
        assertEquals(1, openings.size());
        return openings.getFirst();
    }

    private static String order(SandboxView view) {
        return view.agents().stream().map(a -> a.position().x() + ":" + a.position().y())
                .collect(java.util.stream.Collectors.joining("/"));
    }
}
