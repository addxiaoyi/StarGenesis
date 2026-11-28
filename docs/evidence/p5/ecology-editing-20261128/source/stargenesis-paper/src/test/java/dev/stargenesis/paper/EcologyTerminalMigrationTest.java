package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.sim.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EcologyTerminalMigrationTest {
    private static final UUID OWNER = new UUID(0, 113);

    @Test
    void sessionLifespanFloorCanBeSavedAndRepeatedWithoutPoisoningTheCheckpoint() {
        var session = EcologySession.start(OWNER);
        byte[] aged;
        try (var world = EcologyWorld.restore(EcologyCheckpointCodec.decode(session.encodeCheckpoint(OWNER)))) {
            for (int i = 0; i < 41; i++) world.editGenome(0, 2, -1);
            for (int i = 0; i < 6; i++) world.step();
            aged = EcologyCheckpointCodec.encode(world.checkpoint());
        }
        var resumed = EcologySession.resume(OWNER, aged);
        assertEquals(6, resumed.snapshot(OWNER).organisms().getFirst().age());
        resumed.editGenome(OWNER, 0, 2, -1);
        assertArrayEquals(aged, resumed.encodeCheckpoint(OWNER));
        resumed.editGenome(OWNER, 0, 2, 1);
        assertEquals(8, resumed.snapshot(OWNER).organisms().getFirst().genome().lifespanTicks());
        resumed.editGenome(OWNER, 0, 2, -1);
        assertArrayEquals(aged, resumed.encodeCheckpoint(OWNER));
        assertEquals(resumed.step(OWNER), EcologySession.resume(OWNER, aged).step(OWNER));
    }

    @Test
    void terminalLegacyCatalogUpgradesOnceAndRetainsTheFinalPopulationAndLedgers() {
        var current = EcologySession.start(OWNER).settings(OWNER);
        var legacy = current.withReactionNetwork(List.of(), List.of(), Map.of());
        EcologyCheckpoint before;
        try (var world = new EcologyWorld(legacy)) {
            // Keep one original founder alive to reach the configured 3,000-step limit deterministically.
            for (int i = 48; i < 3001; i++) world.editGenome(0, 2, 1);
            for (int i = 4; i < 3000; i++) world.editGenome(0, 3, 1);
            for (int i = 0; i < legacy.maxSteps(); i++) world.step();
            before = world.checkpoint();
        }
        assertEquals(3000, before.snapshot().tick());
        byte[] original = EcologyCheckpointCodec.encode(before);
        var resumed = EcologySession.resume(OWNER, original);
        var after = resumed.snapshot(OWNER);
        assertEquals(before.snapshot().statistics(), after.statistics());
        assertEquals(before.snapshot().organisms(), after.organisms());
        assertEquals(before.snapshot().habitatCells(), after.habitatCells());
        assertEquals(before.snapshot().tick(), after.tick());
        assertEquals(current.reactionSpecies(), resumed.settings(OWNER).reactionSpecies());
        assertTrue(after.reactionInventory().values().stream().allMatch(value -> value == 0));
        assertTrue(resumed.settings(OWNER).initialReactionInventory().values().stream().allMatch(value -> value == 0));
        byte[] migrated = resumed.encodeCheckpoint(OWNER);
        assertArrayEquals(migrated, EcologySession.resume(OWNER, migrated).encodeCheckpoint(OWNER));
        assertThrows(IllegalStateException.class, () -> resumed.step(OWNER));
        assertThrows(IllegalStateException.class, () -> resumed.editGenome(OWNER, 0, 0, 1));
        assertThrows(IllegalStateException.class, () -> resumed.addReaction(OWNER, new MatterReaction(
                new DesignId("test:feed"), Map.of(new DesignId("ecology:biomass"), 1),
                Map.of(EcologyWorld.EDIBLE_MATTER_ID, 2), 1)));
        assertArrayEquals(migrated, resumed.encodeCheckpoint(OWNER));
        assertThrows(IllegalArgumentException.class, () -> EcologySession.resume(new UUID(0, 114), original));
        assertArrayEquals(original, EcologyCheckpointCodec.encode(before));
    }
}
