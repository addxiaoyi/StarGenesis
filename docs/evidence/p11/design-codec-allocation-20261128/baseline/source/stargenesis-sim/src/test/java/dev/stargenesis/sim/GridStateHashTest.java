package dev.stargenesis.sim;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.StepInput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class GridStateHashTest {
    private static final AgentId ACTOR = new AgentId(new UUID(Long.MIN_VALUE, Long.MAX_VALUE));

    @Test
    void hashesMatchTheDocumentedGridOneLayoutAcrossSizesSettingsAndMutations() throws Exception {
        for (int width : List.of(1, 3, 16, 64)) {
            int height = width == 3 ? 5 : width;
            int count = Math.min(width * height, 256);
            List<GridAgentStart> starts = new ArrayList<>();
            for (int i = 0; i < count; i++) starts.add(new GridAgentStart(
                    new AgentId(new UUID((i % 2 == 0 ? Long.MIN_VALUE : 0) + i, Long.MAX_VALUE - i)), i % width, i / width));
            Collections.reverse(starts);
            GridWorldSettings settings = new GridWorldSettings("grid-hash-" + width, Long.MIN_VALUE + 93,
                    width, height, 37, new SimulationBudget(129, 256, 17, 8, 33, 513), starts);
            try (GridSimulationWorld world = new GridSimulationWorld(settings)) {
                assertHash(world);
                for (int tick = 0; tick < 8; tick++) {
                    GridWorldSnapshot before = world.snapshot();
                    String action = switch (tick) {
                        case 0 -> "gather";
                        case 1 -> "deposit";
                        case 2 -> "move";
                        case 3 -> "unknown_action";
                        default -> "wait";
                    };
                    Map<String, Long> args = switch (tick) {
                        case 1 -> Map.of("amount", 1L);
                        case 2 -> Map.of("dx", 0L, "dy", 1L);
                        case 5 -> Map.of("invalid", Long.MIN_VALUE);
                        default -> Map.of();
                    };
                    long sequence = tick;
                    List<StepInput.Command> commands = tick == 7 ? List.of() : starts.stream()
                            .map(start -> new StepInput.Command(start.id(), sequence, action, args)).toList();
                    var result = world.step(new StepInput(tick, commands));
                    assertHash(world);
                    assertEquals(world.stateHash(), result.stateHash());
                    assertNotEquals(before.stateHash(), result.stateHash(), "Every step hashes its new tick");
                    assertEquals(tick, before.tick(), "Previously returned snapshots remain detached");
                    if (tick == 1) {
                        try (GridSimulationWorld restored = GridSimulationWorld.restore(world.checkpoint())) {
                            assertHash(restored);
                            assertEquals(world.snapshot(), restored.snapshot());
                        }
                    }
                }
                GridWorldCheckpoint terminal = world.checkpoint();
                assertThrows(IllegalStateException.class, () -> world.step(new StepInput(8, List.of())));
                assertEquals(terminal, world.checkpoint());
                assertHash(world);
                try (GridSimulationWorld replayed = GridSimulationWorld.replay(world.replayLog())) {
                    assertEquals(world.snapshot(), replayed.snapshot());
                    assertHash(replayed);
                }
            }
        }
    }

    @Test
    void restoredHashIsRecomputedAndNeverTrustedFromTheStoredSnapshot() {
        try (GridSimulationWorld world = new GridSimulationWorld(settings())) {
            GridWorldCheckpoint checkpoint = world.checkpoint();
            GridWorldSnapshot snapshot = checkpoint.snapshot();
            GridWorldSnapshot forged = new GridWorldSnapshot(snapshot.engineVersion(), snapshot.worldId(), snapshot.seed(),
                    snapshot.width(), snapshot.height(), snapshot.tick(), snapshot.sharedStock(),
                    snapshot.cells(), snapshot.agents(), "0".repeat(64));
            assertThrows(IllegalArgumentException.class,
                    () -> GridSimulationWorld.restore(new GridWorldCheckpoint(checkpoint.settings(), forged)));
        }
    }

    @Test
    void cachedReadsStillRequireTheOwnerThreadAndAnOpenWorld() throws Exception {
        GridSimulationWorld world = new GridSimulationWorld(settings());
        world.stateHash();
        List<Callable<?>> reads = List.of(world::stateHash, world::snapshot, world::checkpoint, world::replayLog);
        try (world; var executor = Executors.newSingleThreadExecutor()) {
            for (Callable<?> read : reads) {
                ExecutionException failure = assertThrows(ExecutionException.class, () -> executor.submit(read).get());
                assertInstanceOf(IllegalStateException.class, failure.getCause());
            }
        }
        for (Callable<?> read : reads) assertThrows(IllegalStateException.class, read::call);
    }

    @Test
    void invalidTickAndIndependentWorldsCannotContaminateHashState() throws Exception {
        try (GridSimulationWorld first = new GridSimulationWorld(settings());
             GridSimulationWorld second = new GridSimulationWorld(settings())) {
            GridWorldCheckpoint initial = first.checkpoint();
            assertEquals(first.stateHash(), second.stateHash());
            assertThrows(IllegalArgumentException.class, () -> first.step(new StepInput(1, List.of())));
            assertEquals(initial, first.checkpoint());
            first.step(new StepInput(0, List.of(new StepInput.Command(ACTOR, 0, "gather", Map.of()))));
            second.step(new StepInput(0, List.of()));
            assertHash(first);
            assertHash(second);
            assertNotEquals(first.stateHash(), second.stateHash());
            try (GridSimulationWorld restored = GridSimulationWorld.restore(first.checkpoint())) {
                var input = new StepInput(1, List.of(new StepInput.Command(ACTOR, 0, "deposit", Map.of("amount", 1L))));
                assertEquals(first.step(input), restored.step(input));
                assertEquals(first.snapshot(), restored.snapshot());
                assertHash(restored);
            }
        }
    }

    private static GridWorldSettings settings() {
        return new GridWorldSettings("hash-isolation", -3, 4, 4, 111, SimulationBudget.defaults(),
                List.of(new GridAgentStart(ACTOR, 0, 0)));
    }

    private static void assertHash(GridSimulationWorld world) throws Exception {
        GridWorldCheckpoint checkpoint = world.checkpoint();
        String expected = referenceHash(checkpoint);
        assertEquals(expected, world.stateHash());
        assertEquals(expected, checkpoint.snapshot().stateHash());
        assertEquals(expected, world.snapshot().stateHash());
    }

    /** Independent stream encoder of the published grid/1 format; do not use the world's reusable buffer. */
    private static String referenceHash(GridWorldCheckpoint checkpoint) throws Exception {
        GridWorldSettings settings = checkpoint.settings();
        GridWorldSnapshot snapshot = checkpoint.snapshot();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            text(output, "grid/1"); text(output, settings.worldId());
            output.writeLong(settings.seed()); output.writeInt(settings.width()); output.writeInt(settings.height());
            output.writeLong(settings.stepDurationMillis());
            var budget = settings.budget();
            output.writeInt(budget.nodesPerAgentStep()); output.writeInt(budget.maxAgents());
            output.writeInt(budget.pathRequestsPerStep()); output.writeLong(budget.maxSteps());
            output.writeInt(budget.sensorRadius()); output.writeInt(budget.messagesPerStep());
            var starts = settings.agents().stream().sorted(Comparator.comparing(start -> start.id().value().toString())).toList();
            output.writeInt(starts.size());
            for (GridAgentStart start : starts) {
                uuid(output, start.id()); output.writeInt(start.x()); output.writeInt(start.y());
            }
            output.writeLong(snapshot.tick()); output.writeLong(snapshot.sharedStock());
            for (GridWorldSnapshot.Cell cell : snapshot.cells()) {
                output.writeBoolean(cell.blocked()); output.writeLong(cell.resourceUnits());
            }
            var agents = snapshot.agents().stream().sorted(Comparator.comparing(agent -> agent.id().value().toString())).toList();
            output.writeInt(agents.size());
            for (GridWorldSnapshot.Agent agent : agents) {
                uuid(output, agent.id()); output.writeInt(agent.x()); output.writeInt(agent.y()); output.writeLong(agent.inventory());
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
    }

    private static void uuid(DataOutputStream output, AgentId id) throws Exception {
        output.writeLong(id.value().getMostSignificantBits()); output.writeLong(id.value().getLeastSignificantBits());
    }

    private static void text(DataOutputStream output, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8); output.writeInt(bytes.length); output.write(bytes);
    }
}
