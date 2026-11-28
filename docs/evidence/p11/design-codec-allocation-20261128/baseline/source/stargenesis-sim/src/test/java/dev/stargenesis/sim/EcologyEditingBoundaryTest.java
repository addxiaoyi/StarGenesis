package dev.stargenesis.sim;

import dev.stargenesis.api.design.DesignId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class EcologyEditingBoundaryTest {
    private static EcologySettings settings(long maxSteps) {
        return new EcologySettings("edit-boundary", 1, 1, maxSteps, 0, 0, 100, 0, 0,
                List.of(new EcologyFounder(new EcologyGenome(1, 1, 5, 1), 100)));
    }

    @Test
    void shorteningLifespanStopsAboveCurrentAgeAndKeepsEveryCheckpointRecoverable() {
        try (EcologyWorld world = new EcologyWorld(settings(10))) {
            for (int i = 0; i < 3; i++) world.step();
            var before = world.snapshot();
            world.editGenome(0, 2, -1);
            var shortened = world.checkpoint();
            assertEquals(4, shortened.snapshot().organisms().getFirst().genome().lifespanTicks());
            assertEquals(before.statistics(), shortened.snapshot().statistics());
            assertEquals(before.tick(), shortened.snapshot().tick());
            assertNotEquals(before.stateHash(), shortened.snapshot().stateHash());
            for (int attempt = 0; attempt < 3; attempt++) {
                world.editGenome(0, 2, -1);
                assertEquals(shortened, world.checkpoint());
                assertEquals(shortened, EcologyCheckpointCodec.decode(EcologyCheckpointCodec.encode(world.checkpoint())));
            }
            world.editGenome(0, 2, 1);
            assertEquals(5, world.snapshot().organisms().getFirst().genome().lifespanTicks());
            world.editGenome(0, 2, -1);
            assertEquals(shortened, world.checkpoint());
            try (EcologyWorld restored = EcologyWorld.restore(shortened)) {
                assertEquals(world.step(), restored.step());
                assertTrue(world.snapshot().organisms().isEmpty());
                assertEquals(world.checkpoint(), EcologyCheckpointCodec.decode(EcologyCheckpointCodec.encode(world.checkpoint())));
            }
        }
    }

    @Test
    void invalidGenomeEditDoesNotChangeStateAndMaturityStillLimitsLifespan() {
        try (EcologyWorld world = new EcologyWorld(settings(10))) {
            world.editGenome(0, 3, 1);
            world.editGenome(0, 3, 1);
            world.editGenome(0, 2, -1);
            var checkpoint = world.checkpoint();
            world.editGenome(0, 2, -1);
            assertEquals(checkpoint, world.checkpoint());
            assertThrows(IllegalArgumentException.class, () -> world.editGenome(0, 2, 0));
            assertThrows(IllegalArgumentException.class, () -> world.editGenome(0, 4, -1));
            assertThrows(IllegalArgumentException.class, () -> world.editGenome(99, 2, -1));
            assertEquals(checkpoint, world.checkpoint());
        }
    }

    @Test
    void emptyCatalogMigrationAfterLastStepPreservesStateAndDoesNotReopenEditing() {
        try (EcologyWorld world = new EcologyWorld(settings(1))) {
            assertTrue(world.step().terminal());
            var before = world.snapshot();
            var species = List.of(new MatterSpecies(new DesignId("test:source"), 1),
                    new MatterSpecies(new DesignId("test:target"), 1));
            world.installReactionCatalog(species);
            var migrated = world.checkpoint();
            assertEquals(before.statistics(), migrated.snapshot().statistics());
            assertEquals(before.organisms(), migrated.snapshot().organisms());
            assertEquals(before.habitatCells(), migrated.snapshot().habitatCells());
            assertEquals(before.tick(), migrated.snapshot().tick());
            assertTrue(migrated.settings().initialReactionInventory().values().stream().allMatch(amount -> amount == 0));
            assertTrue(migrated.snapshot().reactionInventory().values().stream().allMatch(amount -> amount == 0));
            assertEquals(migrated, EcologyCheckpointCodec.decode(EcologyCheckpointCodec.encode(migrated)));
            var reaction = new MatterReaction(new DesignId("test:convert"), Map.of(species.get(0).id(), 1),
                    Map.of(species.get(1).id(), 1), 1);
            assertThrows(IllegalStateException.class, world::step);
            assertThrows(IllegalStateException.class, () -> world.editGenome(0, 0, 1));
            assertThrows(IllegalStateException.class, () -> world.addReaction(reaction));
            assertThrows(IllegalStateException.class, () -> world.removeReaction(reaction.id()));
            assertThrows(IllegalStateException.class, () -> world.installReactionCatalog(species));
            assertEquals(migrated, world.checkpoint());
        }
    }

    @Test
    void invalidTerminalCatalogIsAtomicAndThreadAndClosedChecksStillApply() throws Exception {
        EcologyWorld world = new EcologyWorld(settings(1));
        var species = List.of(new MatterSpecies(EcologyWorld.EDIBLE_MATTER_ID, 1));
        try (world; var executor = Executors.newSingleThreadExecutor()) {
            world.step();
            var terminal = world.checkpoint();
            assertThrows(IllegalArgumentException.class, () -> world.installReactionCatalog(
                    List.of(new MatterSpecies(EcologyWorld.EDIBLE_MATTER_ID, 2))));
            assertThrows(IllegalArgumentException.class, () -> world.installReactionCatalog(
                    List.of(species.getFirst(), species.getFirst())));
            assertEquals(terminal, world.checkpoint());
            var failure = assertThrows(ExecutionException.class,
                    () -> executor.submit(() -> world.installReactionCatalog(species)).get());
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(terminal, world.checkpoint());
            world.installReactionCatalog(species);
        }
        assertThrows(IllegalStateException.class, () -> world.installReactionCatalog(species));
    }
}
