package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.GridSimulationWorld;
import dev.stargenesis.sim.GridWorldCheckpoint;
import dev.stargenesis.sim.GridWorldCheckpointCodec;
import dev.stargenesis.sim.GridWorldReplayCheckpoint;
import dev.stargenesis.sim.GridWorldReplayCheckpointCodec;
import dev.stargenesis.sim.GridWorldSnapshot;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LaboratorySessionTest {
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000123");

    @Test
    void playerCheckpointSurvivesSessionRecreationAndActionsConserveResources() {
        LaboratorySession first = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        long initialTotal = total(first.snapshot());
        first.act("gather", Map.of());

        LaboratorySession resumed = LaboratorySession.resume(PLAYER, first.encodeCheckpoint(), SimulationBudget.defaults(), 100);
        assertEquals(first.snapshot(), resumed.snapshot());
        resumed.act("deposit", Map.of("amount", 1L));
        assertEquals(initialTotal, total(resumed.snapshot()));
        assertEquals(1, resumed.snapshot().sharedStock());
    }

    @Test
    void checkpointCannotBeLoadedForAnotherPlayerOrDifferentServerBudget() {
        LaboratorySession session = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        for (byte[] checkpoint : List.of(session.encodeCheckpoint(), GridWorldCheckpointCodec.encode(initialCheckpoint()))) {
            assertThrows(IllegalArgumentException.class, () -> LaboratorySession.resume(
                    UUID.fromString("00000000-0000-0000-0000-000000000124"), checkpoint, SimulationBudget.defaults(), 100));
            assertThrows(IllegalArgumentException.class, () -> LaboratorySession.resume(PLAYER, checkpoint,
                    new SimulationBudget(64, 8, 4, 1000, 8, 32), 100));
            assertThrows(IllegalArgumentException.class,
                    () -> LaboratorySession.resume(PLAYER, checkpoint, SimulationBudget.defaults(), 200));
        }
        assertThrows(IllegalArgumentException.class,
                () -> LaboratorySession.resume(PLAYER, new byte[] {1, 2}, SimulationBudget.defaults(), 100));
    }

    @Test
    void boundedProgramCompilesRunsAgainstPlayerSnapshotAndPersistsItsAction() {
        LaboratorySession session = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        LaboratorySession.ProgramRun run = session.run(harvest());

        assertEquals("COMPLETED", run.execution().status());
        assertEquals("gather", run.execution().commands().getFirst().action());
        assertNotNull(run.step());
        assertEquals(1, session.snapshot().tick());
        assertEquals(1, session.snapshot().agents().getFirst().inventory());
        LaboratorySession resumed = LaboratorySession.resume(PLAYER, session.encodeCheckpoint(), SimulationBudget.defaults(), 100);
        assertEquals(session.snapshot(), resumed.snapshot());
    }

    @Test
    void playerReplayCheckpointRetainsEveryActionAndRejectsTamperedCurrentState() {
        LaboratorySession session = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        session.act("gather", Map.of());
        session.act("deposit", Map.of("amount", 1L));

        byte[] encoded = session.encodeCheckpoint();
        LaboratorySession restored = LaboratorySession.resume(PLAYER, encoded, SimulationBudget.defaults(), 100);
        assertEquals(session.snapshot(), restored.snapshot());
        assertEquals(2, restored.snapshot().tick());
        assertEquals(1, restored.snapshot().sharedStock());
        byte[] damaged = encoded.clone();
        damaged[damaged.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class,
                () -> LaboratorySession.resume(PLAYER, damaged, SimulationBudget.defaults(), 100));
    }

    @Test
    void legacySnapshotBecomesValidatedReplayBaselineAndKeepsSubsequentActions() {
        LaboratorySession original = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        original.act("gather", Map.of());
        GridWorldCheckpoint legacy = GridWorldReplayCheckpointCodec.decode(original.encodeCheckpoint()).current();
        LaboratorySession migrated = resume(GridWorldCheckpointCodec.encode(legacy));
        assertEquals(original.snapshot(), migrated.snapshot());
        GridWorldReplayCheckpoint migratedReplay = GridWorldReplayCheckpointCodec.decode(migrated.encodeCheckpoint());
        assertEquals(legacy, migratedReplay.baseline());
        assertTrue(migratedReplay.inputs().isEmpty());
        migrated.act("deposit", Map.of("amount", 1L));
        GridWorldReplayCheckpoint advanced = GridWorldReplayCheckpointCodec.decode(migrated.encodeCheckpoint());
        assertEquals(legacy, advanced.baseline());
        assertEquals(List.of(new StepInput(1, List.of(new StepInput.Command(new AgentId(PLAYER), 0,
                "deposit", Map.of("amount", 1L))))), advanced.inputs());
        assertEquals(migrated.snapshot(), resume(migrated.encodeCheckpoint()).snapshot());
        assertEquals(total(original.snapshot()), total(migrated.snapshot()));
    }

    @Test
    void legacyParsingCannotBypassHashTerrainOrConservationValidation() {
        GridWorldCheckpoint valid = initialCheckpoint();
        GridWorldSnapshot snapshot = valid.snapshot();
        List<GridWorldSnapshot.Cell> changedTerrain = new ArrayList<>(snapshot.cells());
        int index = java.util.stream.IntStream.range(0, changedTerrain.size())
                .filter(i -> changedTerrain.get(i).blocked()).findFirst().orElseThrow();
        GridWorldSnapshot.Cell blocked = changedTerrain.get(index);
        changedTerrain.set(index, new GridWorldSnapshot.Cell(blocked.x(), blocked.y(), false, 0));
        for (GridWorldSnapshot invalid : List.of(
                copy(snapshot, snapshot.sharedStock(), snapshot.cells(), "0".repeat(64)),
                copy(snapshot, snapshot.sharedStock() + 1, snapshot.cells(), snapshot.stateHash()),
                copy(snapshot, snapshot.sharedStock(), changedTerrain, snapshot.stateHash()))) {
            byte[] encoded = GridWorldCheckpointCodec.encode(new GridWorldCheckpoint(valid.settings(), invalid));
            assertEquals(invalid, GridWorldCheckpointCodec.decode(encoded).snapshot());
            assertThrows(IllegalArgumentException.class, () -> resume(encoded));
        }
    }

    @Test
    void replayStillRejectsAnInvalidBaselineEvenWhenCurrentMatchesIt() {
        GridWorldCheckpoint valid = initialCheckpoint();
        GridWorldSnapshot snapshot = valid.snapshot();
        GridWorldCheckpoint invalid = new GridWorldCheckpoint(valid.settings(),
                copy(snapshot, snapshot.sharedStock(), snapshot.cells(), "0".repeat(64)));
        byte[] encoded = GridWorldReplayCheckpointCodec.encode(new GridWorldReplayCheckpoint(invalid, invalid, List.of()));
        assertThrows(IllegalArgumentException.class, () -> resume(encoded));
    }

    @Test
    void replayStillRejectsValidButUnrelatedCurrentStateAndChangedInputs() {
        LaboratorySession gathered = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        gathered.act("gather", Map.of());
        GridWorldReplayCheckpoint replay = GridWorldReplayCheckpointCodec.decode(gathered.encodeCheckpoint());
        LaboratorySession waited = LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100);
        waited.act("wait", Map.of());
        GridWorldReplayCheckpoint other = GridWorldReplayCheckpointCodec.decode(waited.encodeCheckpoint());
        for (GridWorldReplayCheckpoint forged : List.of(
                new GridWorldReplayCheckpoint(replay.baseline(), other.current(), replay.inputs()),
                new GridWorldReplayCheckpoint(replay.baseline(), replay.current(), other.inputs()))) {
            byte[] encoded = GridWorldReplayCheckpointCodec.encode(forged);
            assertThrows(IllegalArgumentException.class, () -> resume(encoded));
        }
    }

    @Test
    void publishedSnapshotsStayImmutableAcrossActionsAndFailedThenSuccessfulPreviewApply() {
        LaboratorySession session = resume(LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100).encodeCheckpoint());
        GridWorldSnapshot initial = session.snapshot();
        byte[] initialBytes = session.encodeCheckpoint();
        assertThrows(UnsupportedOperationException.class, () -> initial.cells().clear());
        assertThrows(UnsupportedOperationException.class, () -> initial.agents().clear());
        session.act("gather", Map.of());
        GridWorldSnapshot gathered = session.snapshot();
        ProgramDebugSession debug = session.debug(harvest());
        debug.continueExecution();
        byte[] beforeApply = session.encodeCheckpoint();
        assertThrows(IllegalStateException.class, () -> session.apply(debug, bytes -> {
            java.util.Arrays.fill(bytes, (byte) 0);
            throw new IllegalStateException("write failed");
        }));
        assertTrue(debug.canApply());
        assertEquals(gathered, session.snapshot());
        assertArrayEquals(beforeApply, session.encodeCheckpoint());
        LaboratorySession.ProgramRun applied = session.apply(debug, bytes -> java.util.Arrays.fill(bytes, (byte) 0));
        byte[] detachedResult = applied.checkpoint();
        java.util.Arrays.fill(detachedResult, (byte) 0);
        assertArrayEquals(applied.checkpoint(), session.encodeCheckpoint());
        assertEquals(session.snapshot(), resume(applied.checkpoint()).snapshot());
        assertEquals(initial, resume(initialBytes).snapshot());
        assertEquals(gathered, debug.snapshot());
        assertEquals(0, initial.tick());
        assertEquals(1, gathered.tick());
        assertEquals(2, session.snapshot().tick());
        assertEquals(total(initial), total(session.snapshot()));
    }

    @Test
    void fullReplayRemainsReadableAndRejectsFurtherActionsBeforePublishingOrPersisting() {
        SimulationBudget budget = new SimulationBudget(128, 16, 8, 5000, 16, 64);
        LaboratorySession initial = LaboratorySession.start(PLAYER, budget, 100);
        GridWorldCheckpoint baseline = GridWorldReplayCheckpointCodec.decode(initial.encodeCheckpoint()).baseline();
        List<StepInput> inputs = new ArrayList<>();
        byte[] encoded;
        try (GridSimulationWorld world = GridSimulationWorld.restore(baseline)) {
            for (int i = 0; i < GridWorldReplayCheckpoint.MAX_REPLAY_COMMANDS - 1; i++) {
                StepInput input = new StepInput(i, List.of(new StepInput.Command(new AgentId(PLAYER), 0, "wait", Map.of())));
                world.step(input);
                inputs.add(input);
            }
            encoded = GridWorldReplayCheckpointCodec.encode(new GridWorldReplayCheckpoint(baseline, world.checkpoint(), inputs));
        }
        LaboratorySession session = LaboratorySession.resume(PLAYER, encoded, budget, 100);
        session.act("gather", Map.of());
        byte[] full = session.encodeCheckpoint();
        GridWorldSnapshot snapshot = session.snapshot();
        assertEquals(GridWorldReplayCheckpoint.MAX_REPLAY_COMMANDS, snapshot.tick());
        assertEquals(snapshot, LaboratorySession.resume(PLAYER, full, budget, 100).snapshot());
        assertThrows(IllegalArgumentException.class, () -> session.act("wait", Map.of()));
        Program wait = new Program(harvest().metadata(), List.of(new Program.Node("wait", Program.Operation.WAIT,
                Program.ValueType.NONE, Program.ValueType.NONE, Map.of())), List.of(), 16);
        DesignCodec codec = new DesignCodec();
        ProgramDebugSession debug = session.debug((Program) codec.load(codec.writeEdited(wait, PLAYER)));
        debug.continueExecution();
        assertEquals(1, debug.result().commands().size());
        assertThrows(IllegalArgumentException.class, () -> session.apply(debug, bytes -> fail("Full replay must not be persisted")));
        assertTrue(debug.canApply());
        assertEquals(snapshot, session.snapshot());
        assertArrayEquals(full, session.encodeCheckpoint());
    }

    private static LaboratorySession resume(byte[] bytes) {
        return LaboratorySession.resume(PLAYER, bytes, SimulationBudget.defaults(), 100);
    }

    private static GridWorldCheckpoint initialCheckpoint() {
        return GridWorldReplayCheckpointCodec.decode(
                LaboratorySession.start(PLAYER, SimulationBudget.defaults(), 100).encodeCheckpoint()).baseline();
    }

    private static GridWorldSnapshot copy(GridWorldSnapshot snapshot, long stock, List<GridWorldSnapshot.Cell> cells, String hash) {
        return new GridWorldSnapshot(snapshot.engineVersion(), snapshot.worldId(), snapshot.seed(), snapshot.width(),
                snapshot.height(), snapshot.tick(), stock, cells, snapshot.agents(), hash);
    }

    private static Program harvest() {
        Program program = new Program(new DesignMetadata(new DesignId("genesis:test-program"), 1, "1.0.0",
                PLAYER, "test:program", List.of(), "0".repeat(64), new DesignPermissions(true, true, Set.of())),
                List.of(new Program.Node("resource", Program.Operation.SENSE, Program.ValueType.NONE,
                                Program.ValueType.RESOURCE, Map.of("field", "resource_here")),
                        new Program.Node("harvest", Program.Operation.HARVEST, Program.ValueType.RESOURCE,
                                Program.ValueType.NONE, Map.of())),
                List.of(new Program.Edge("resource", "harvest")), 16);
        DesignCodec codec = new DesignCodec();
        return (Program) codec.load(codec.writeEdited(program, PLAYER));
    }

    private static long total(GridWorldSnapshot snapshot) {
        return snapshot.cells().stream().mapToLong(GridWorldSnapshot.Cell::resourceUnits).sum()
                + snapshot.agents().stream().mapToLong(GridWorldSnapshot.Agent::inventory).sum()
                + snapshot.sharedStock();
    }
}
