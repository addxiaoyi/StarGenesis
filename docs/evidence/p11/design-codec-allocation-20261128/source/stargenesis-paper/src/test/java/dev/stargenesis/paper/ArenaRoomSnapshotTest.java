package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld.Action;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaRoomSnapshotTest {
    @Test void rosterAndPartialInputsPreserveWorldViewsUntilTheWholeTurnCommits() {
        var room = new ArenaRoom(id(100), id(1), ruleset());
        var initial = room.snapshot();
        seatAndStart(room);
        assertEquals(initial, room.snapshot());
        room.submit(id(1), 0, Action.EAST, 0);
        room.submit(id(2), 0, Action.WAIT, 0);
        room.submit(id(3), 0, Action.WAIT, 0);
        assertEquals(initial, room.snapshot());
        var before = room.checkpoint();
        assertThrows(IllegalArgumentException.class, () -> room.submit(id(4), 0, Action.EAST, 0));
        assertEquals(before, room.checkpoint());
        var candidate = room.copy();
        candidate.submit(id(4), 0, Action.WAIT, 0);
        assertEquals(before, room.checkpoint());
        assertEquals(initial, room.snapshot());
        assertEquals(1, candidate.snapshot().tick());
        assertEquals(0, candidate.submittedCount());
        var restored = ArenaRoom.restore(ArenaRoomCheckpointCodec.decode(
                ArenaRoomCheckpointCodec.encode(candidate.checkpoint())), ruleset(), 1);
        assertEquals(candidate.snapshot(), restored.snapshot());
        assertEquals(candidate.checkpoint(), restored.checkpoint());
    }

    @Test void timeoutCandidateCannotChangeThePendingRoomAndEachBranchRemainsRecoverable() {
        var room = new ArenaRoom(id(100), id(1), ruleset());
        seatAndStart(room);
        room.submit(id(1), 0, Action.EAST, 0);
        var before = room.checkpoint();
        var candidate = room.copy();
        candidate.expire(ArenaRoom.TURN_NANOS);
        assertEquals(before, room.checkpoint());
        assertEquals(0, room.snapshot().tick());
        assertEquals(1, candidate.snapshot().tick());
        assertEquals(room.snapshot(), ArenaRoom.restore(before, ruleset(), 10).snapshot());
        assertEquals(candidate.snapshot(), ArenaRoom.restore(candidate.checkpoint(), ruleset(), 10).snapshot());
        assertTrue(room.due(ArenaRoom.TURN_NANOS));
        assertFalse(candidate.due(ArenaRoom.TURN_NANOS));
    }

    private static void seatAndStart(ArenaRoom room) {
        room.join(id(1), "red:1"); room.join(id(2), "red:2");
        room.join(id(3), "blue:1"); room.join(id(4), "blue:2");
        room.start(id(1), 0);
    }

    private static UUID id(long value) { return new UUID(0, value); }
    private static ArenaRuleset ruleset() {
        try (var input = ArenaRoomSnapshotTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            return (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
