package dev.stargenesis.sim;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRuleset.Cell;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import dev.stargenesis.sim.ArenaMatchWorld.Outcome;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ArenaSnapshotLifecycleTest {
    @Test void copiedWorldsEvolveIndependentlyAndPreviouslyReadSnapshotsStayUnchanged() {
        var world = new ArenaMatchWorld(ruleset());
        var before = world.snapshot();
        var copy = world.copy();
        var copiedBefore = copy.snapshot();
        world.step(actions(Action.EAST, Action.WAIT));
        var originalAfter = world.snapshot();
        assertEquals(before, copy.snapshot());
        copy.step(actions(Action.WAIT, Action.WEST));
        assertEquals(originalAfter, world.snapshot());
        assertNotEquals(originalAfter, copy.snapshot());
        assertEquals(before, copiedBefore);
        assertEquals(0, before.tick());
        assertEquals(0, before.units().stream().filter(unit -> unit.id().equals("red:1")).findFirst().orElseThrow().x());
        assertThrows(UnsupportedOperationException.class, () -> before.units().clear());
        assertThrows(UnsupportedOperationException.class, () -> before.teams().clear());
        assertThrows(UnsupportedOperationException.class, () -> before.objectives().clear());
        assertEquals(world.snapshot(), ArenaMatchWorld.restore(ruleset(), world.checkpoint()).snapshot());
        assertEquals(copy.snapshot(), ArenaMatchWorld.restore(ruleset(), copy.checkpoint()).snapshot());
    }

    @Test void anUnreadWorldCanBeCopiedBeforeEitherBranchIsQueriedOrAdvanced() {
        var world = new ArenaMatchWorld(ruleset());
        var copy = world.copy();
        var original = world.snapshot();
        copy.step(actions(Action.EAST, Action.WAIT));
        assertEquals(original, world.snapshot());
        assertEquals(1, copy.snapshot().tick());
        assertNotEquals(world.snapshot().stateHash(), copy.snapshot().stateHash());
    }

    @Test void rejectedActionsPreserveTheCurrentViewAndCheckpointBeforeAValidRetry() {
        var world = new ArenaMatchWorld(ruleset());
        var before = world.snapshot();
        var checkpoint = world.checkpoint();
        assertThrows(IllegalArgumentException.class, () -> world.step(actions(Action.WEST, Action.WAIT)));
        assertThrows(IllegalArgumentException.class, () -> world.stepContested(actions(Action.WEST, Action.WAIT)));
        assertThrows(IllegalArgumentException.class, () -> world.step(Map.of("red:1", Action.EAST)));
        assertEquals(before, world.snapshot());
        assertEquals(checkpoint, world.checkpoint());
        var step = world.step(actions(Action.EAST, Action.WAIT));
        assertEquals(step.stateHash(), world.snapshot().stateHash());
        assertEquals(step.units(), world.snapshot().units());
        assertEquals(1, world.snapshot().tick());
    }

    @Test void contestedWaitsStillAdvanceTheSnapshotClockAndHash() {
        var world = new ArenaMatchWorld(ruleset());
        var before = world.snapshot();
        var step = world.stepContested(actions(Action.EAST, Action.WEST));
        assertEquals(before.units(), step.units());
        assertEquals(1, world.snapshot().tick());
        assertNotEquals(before.stateHash(), world.snapshot().stateHash());
        assertEquals(step.stateHash(), world.checkpoint().stateHash());
        assertEquals(world.snapshot(), ArenaMatchWorld.restore(ruleset(), world.checkpoint()).snapshot());
    }

    @Test void winningSnapshotSurvivesCopiesRecoveryRejectedStepsAndClosingTheSource() {
        var world = new ArenaMatchWorld(ruleset());
        world.snapshot();
        world.step(actions(Action.EAST, Action.WAIT));
        var result = world.step(actions(Action.SOUTH, Action.WAIT));
        var terminal = world.snapshot();
        assertEquals(Outcome.TEAM_WON, terminal.outcome());
        assertEquals(List.of("red"), terminal.winners());
        assertEquals(result.teams(), terminal.teams());
        assertEquals(result.objectives(), terminal.objectives());
        assertEquals(result.stateHash(), terminal.stateHash());
        var copy = world.copy();
        var recovered = ArenaMatchWorld.restore(ruleset(), world.checkpoint());
        assertEquals(terminal, recovered.snapshot());
        assertEquals(terminal, copy.snapshot());
        assertThrows(IllegalStateException.class, () -> world.step(actions(Action.WAIT, Action.WAIT)));
        assertThrows(IllegalStateException.class, () -> recovered.stepContested(actions(Action.WAIT, Action.WAIT)));
        assertEquals(terminal, world.snapshot());
        world.close();
        assertEquals(terminal, copy.snapshot());
        assertEquals(terminal, recovered.snapshot());
        assertThrows(IllegalStateException.class, world::snapshot);
        assertThrows(IllegalStateException.class, world::checkpoint);
        assertThrows(IllegalStateException.class, world::copy);
    }

    @Test void primedSnapshotsStillEnforceThreadOwnershipAndRestorationChecks() throws Exception {
        var world = new ArenaMatchWorld(ruleset());
        world.snapshot();
        var copy = world.copy();
        var failure = new AtomicReference<Throwable>();
        Thread foreign = new Thread(() -> {
            try { copy.snapshot(); } catch (Throwable thrown) { failure.set(thrown); }
        });
        foreign.start();
        foreign.join();
        assertInstanceOf(IllegalStateException.class, failure.get());
        var valid = world.checkpoint();
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchWorld.restore(ruleset(),
                new ArenaMatchWorld.Checkpoint(valid.tick(), valid.positions(), valid.teamPoints(), "0".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchWorld.restore(ruleset(),
                new ArenaMatchWorld.Checkpoint(0, Map.of("red:1", new Cell(1, 0), "blue:1", new Cell(2, 0)),
                        valid.teamPoints(), valid.stateHash())));
        assertEquals(valid, world.checkpoint());
    }

    private static Map<String, Action> actions(Action red, Action blue) {
        return Map.of("red:1", red, "blue:1", blue);
    }

    private static ArenaRuleset ruleset() {
        try (var input = ArenaSnapshotLifecycleTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            var starter = (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            return new ArenaRuleset(starter.metadata(), 4, 4, 12, 2,
                    new ArenaRuleset.Layout(List.of(), List.of(
                            new ArenaRuleset.Team("red", List.of(new Cell(0, 0))),
                            new ArenaRuleset.Team("blue", List.of(new Cell(2, 0)))), List.of(new Cell(1, 1))),
                    new ArenaRuleset.Victory(ArenaRuleset.Combination.ANY,
                            List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1))));
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
