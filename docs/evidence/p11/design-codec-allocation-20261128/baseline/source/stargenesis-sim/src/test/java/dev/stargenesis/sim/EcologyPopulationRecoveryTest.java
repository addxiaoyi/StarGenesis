package dev.stargenesis.sim;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EcologyPopulationRecoveryTest {
    private static EcologySettings decliningSettings() {
        EcologyGenome genome = new EcologyGenome(1, 4, 20, 19);
        return new EcologySettings("declining", 19, 3, 10, 0, 0, 100, 0, 0,
                List.of(new EcologyFounder(genome, 0), new EcologyFounder(genome, 4),
                        new EcologyFounder(genome, 8)));
    }

    @Test
    void founderDeathsBeforeAnyBirthCanBeSavedRestoredAndContinuedUntilExtinction() {
        try (EcologyWorld world = new EcologyWorld(decliningSettings())) {
            for (int tick = 1; tick <= 3; tick++) {
                try (EcologyWorld peer = EcologyWorld.restore(world.checkpoint())) {
                    assertEquals(world.step(), peer.step());
                    assertEquals(world.snapshot(), peer.snapshot());
                }
                var snapshot = world.snapshot();
                assertEquals(0, snapshot.statistics().births());
                assertEquals(tick, snapshot.statistics().deaths());
                assertEquals(3 - tick, snapshot.statistics().population());
                assertEquals(3, snapshot.statistics().conservedMatter());
                byte[] encoded = EcologyCheckpointCodec.encode(world.checkpoint());
                var decoded = EcologyCheckpointCodec.decode(encoded);
                assertEquals(world.checkpoint(), decoded);
                assertArrayEquals(encoded, EcologyCheckpointCodec.encode(decoded));
                try (EcologyWorld restored = EcologyWorld.restore(decoded)) {
                    assertEquals(snapshot, restored.snapshot());
                    if (tick == 3) assertThrows(IllegalStateException.class, restored::step);
                }
            }
        }
    }

    @Test
    void agedFounderDeathHasARecoverableTerminalCheckpoint() {
        var settings = new EcologySettings("aged-founder", 7, 1, 10, 0, 0, 100, 0, 0,
                List.of(new EcologyFounder(new EcologyGenome(1, 1, 2, 1), 10)));
        try (EcologyWorld world = new EcologyWorld(settings)) {
            world.step();
            var result = world.step();
            assertTrue(result.terminal());
            assertEquals("EXTINCT", result.terminalReason());
            assertTrue(result.events().stream().anyMatch(event -> event.type() == EcologyEvent.Type.AGED));
            assertEquals(world.checkpoint(), EcologyCheckpointCodec.decode(EcologyCheckpointCodec.encode(world.checkpoint())));
        }
    }

    @Test
    void allLegacyFormatsMigrateAPopulationSmallerThanItsFounders() throws Exception {
        verifyLegacyRecovery(1);
    }

    @Test
    void allLegacyFormatsMigrateAnExtinctPopulation() throws Exception {
        verifyLegacyRecovery(3);
    }

    private static void verifyLegacyRecovery(int steps) throws Exception {
        try (EcologyWorld world = new EcologyWorld(decliningSettings())) {
            for (int i = 0; i < steps; i++) world.step();
            var snapshot = world.snapshot();
            for (int version = 1; version <= 3; version++) {
                byte[] legacy = EcologyLegacyPopulationFixture.encode(world.checkpoint(), version, 0, steps);
                var migrated = EcologyCheckpointCodec.decode(legacy, 0);
                assertEquals(snapshot.organisms().size(), migrated.snapshot().organisms().size());
                assertEquals(steps, migrated.snapshot().statistics().deaths());
                assertEquals(0, migrated.snapshot().statistics().births());
                assertEquals(snapshot.statistics().conservedMatter(), migrated.snapshot().statistics().conservedMatter());
                assertEquals(version == 1 ? snapshot.statistics().organismEnergy() : world.checkpoint().energyBaseline(),
                        migrated.energyBaseline());
                byte[] current = EcologyCheckpointCodec.encode(migrated);
                assertEquals(migrated, EcologyCheckpointCodec.decode(current));
                try (EcologyWorld restored = EcologyWorld.restore(migrated)) {
                    if (steps == 3) assertThrows(IllegalStateException.class, restored::step);
                    else {
                        assertEquals(1, restored.step().statistics().population());
                        assertEquals(restored.checkpoint(), EcologyCheckpointCodec.decode(
                                EcologyCheckpointCodec.encode(restored.checkpoint())));
                    }
                }
                byte[] tampered = legacy.clone(); tampered[tampered.length - 1] ^= 1;
                assertThrows(IllegalArgumentException.class, () -> EcologyCheckpointCodec.decode(tampered, 0));
            }
        }
    }

    @Test
    void legacyPopulationCounterMismatchesAndOverflowsAreRejectedEvenWithMatchingHashes() throws Exception {
        try (EcologyWorld world = new EcologyWorld(decliningSettings())) {
            world.step();
            for (int version = 1; version <= 3; version++) {
                for (long[] counters : List.of(new long[]{1, 1}, new long[]{0, 4}, new long[]{-1, 0},
                        new long[]{0, -1}, new long[]{Long.MAX_VALUE, 1}, new long[]{0, Long.MAX_VALUE})) {
                    byte[] forged = EcologyLegacyPopulationFixture.encode(world.checkpoint(), version, counters[0], counters[1]);
                    assertThrows(IllegalArgumentException.class, () -> EcologyCheckpointCodec.decode(forged, 0));
                }
            }
        }
    }

    @Test
    void currentPopulationCountersCannotDisagreeWithTheNumberOfSurvivors() {
        try (EcologyWorld world = new EcologyWorld(decliningSettings())) {
            world.step();
            var checkpoint = world.checkpoint();
            var snapshot = checkpoint.snapshot();
            var stats = snapshot.statistics();
            for (long deaths : List.of(0L, 4L, Long.MAX_VALUE)) {
                var forgedStats = new EcologyStatistics(stats.population(), stats.speciesCount(), stats.meanEnergy(),
                        stats.meanAssimilationPermille(), stats.births(), deaths, stats.foodConsumed(), stats.decomposed(),
                        stats.conservedMatter(), stats.availableEnergy(), stats.energyInput(), stats.organismEnergy(),
                        stats.heatReleased(), stats.conservedEnergy());
                var forged = new EcologyCheckpoint(checkpoint.settings(), new EcologySnapshot(snapshot.engineVersion(),
                        snapshot.worldId(), snapshot.seed(), snapshot.tick(), snapshot.nutrient(), snapshot.waste(),
                        snapshot.organisms(), snapshot.reactionInventory(), snapshot.habitatCells(), forgedStats,
                        snapshot.stateHash()), checkpoint.energyBaseline());
                assertThrows(IllegalArgumentException.class, () -> EcologyWorld.restore(forged));
                assertThrows(IllegalArgumentException.class, () -> EcologyCheckpointCodec.encode(forged));
            }
        }
    }
}
