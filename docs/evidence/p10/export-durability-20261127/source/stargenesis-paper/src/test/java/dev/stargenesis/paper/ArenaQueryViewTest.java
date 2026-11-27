package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaQueryViewTest {
    @Test
    void everyMaximumLengthRoomIsReachableWithoutRelayTruncation() {
        ArenaRuleset rules = rules(128, 64, false);
        ArenaRoom template = new ArenaRoom(id(1), id(2), rules);
        List<ArenaRoom> rooms = new ArrayList<>();
        for (int i = 1; i <= 256; i++) {
            ArenaRoom.Data data = template.checkpoint();
            rooms.add(ArenaRoom.restore(new ArenaRoom.Data(2, id(i), data.host(), data.release(), data.seats(),
                    data.pending(), false, data.world(), Long.MAX_VALUE - 1), rules, 0));
        }
        Collections.reverse(rooms);
        Set<String> seen = new HashSet<>();
        for (int page = 1; page <= 32; page++) {
            String view = ArenaMatchService.formatRooms(rooms, page);
            assertTrue(view.startsWith("竞技房间 " + page + "/32\n"));
            assertUntruncated(view);
            List<String> rows = view.lines().skip(1).toList();
            assertEquals(8, rows.size());
            for (int i = 0; i < rows.size(); i++) {
                String expected = id((page - 1) * 8L + i + 1).toString();
                assertTrue(rows.get(i).startsWith(expected + " | "));
                assertTrue(rows.get(i).contains(rules.metadata().id().value() + "@999999.999999.999999"));
                assertTrue(seen.add(expected));
            }
        }
        assertEquals(256, seen.size());
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRooms(rooms, 0));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRooms(rooms, 33));
    }

    @Test
    void completedRoomsUseCompactSummariesAndDoNotDisplaceLaterRooms() {
        ArenaRoom template = started(rules(16, 64, false));
        for (int i = 0; i < 16; i++) template.expire(ArenaRoom.TURN_NANOS * (i + 1));
        assertTrue(template.finished());
        List<ArenaRoom> rooms = new ArrayList<>();
        ArenaRoom.Data data = template.checkpoint();
        for (int i = 0; i < 9; i++) rooms.add(ArenaRoom.restore(new ArenaRoom.Data(2, id(i + 100), data.host(),
                data.release(), data.seats(), data.pending(), true, data.world(), data.revision()), template.ruleset(), 0));
        assertUntruncated(ArenaMatchService.formatRooms(rooms, 1));
        assertUntruncated(ArenaMatchService.formatRooms(rooms, 2));
        assertEquals(8, ArenaMatchService.formatRooms(rooms, 1).lines().filter(line -> line.contains("已结束")).count());
        assertTrue(ArenaMatchService.formatRooms(rooms, 2).contains(id(108).toString()));
        assertFalse(ArenaMatchService.formatRooms(rooms, 1).contains("单位 ["));
    }

    @Test
    void emptyAndPartiallyFilledPagesHaveExactBounds() {
        assertEquals("当前没有竞技房间。", ArenaMatchService.formatRooms(List.of(), 1));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRooms(List.of(), 2));
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(16, 8, false));
        assertTrue(ArenaMatchService.formatRooms(List.of(room), 1).startsWith("竞技房间 1/1\n"));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRooms(List.of(room), 2));
    }

    @Test
    void everyCellIncludingFarCornersIsReachableInABoundedViewport() {
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(128, 64, false));
        byte[] before = ArenaRoomCheckpointCodec.encode(room.checkpoint());
        for (int x : List.of(0, 2, 63, 125, 127)) for (int y : List.of(0, 1, 63, 126, 127)) {
            String view = ArenaMatchService.formatSpectator(room, x, y);
            int left = Math.min(123, Math.max(0, x - 2)), top = Math.min(125, Math.max(0, y - 1));
            assertTrue(view.contains("视窗 x=" + left + ".." + (left + 4) + " y=" + top + ".." + (top + 2)));
            assertEquals(3, view.lines().skip(1).limit(3).count());
            assertTrue(view.lines().skip(1).limit(3).allMatch(line -> line.length() == 5));
            assertUntruncated(view);
        }
        assertArrayEquals(before, ArenaRoomCheckpointCodec.encode(room.checkpoint()));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatSpectator(room, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatSpectator(room, 0, 128));
    }

    @Test
    void eightCustomTeamsHaveDistinctStableSymbolsInTheirActualCells() {
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(16, 8, false));
        Set<Character> symbols = new HashSet<>();
        for (var unit : room.snapshot().units()) {
            String view = ArenaMatchService.formatSpectator(room, unit.x(), unit.y());
            int top = Math.min(13, Math.max(0, unit.y() - 1)), left = Math.min(11, Math.max(0, unit.x() - 2));
            char symbol = view.lines().skip(1 + unit.y() - top).findFirst().orElseThrow().charAt(unit.x() - left);
            assertTrue(view.contains(symbol + "=" + unit.teamId()));
            assertTrue(symbols.add(symbol));
            assertUntruncated(view);
        }
        assertEquals(8, symbols.size());
    }

    @Test
    void redAndBlueKeepTheirGlyphsAlongsideSixOtherTeams() {
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(16, 8, true));
        String view = ArenaMatchService.formatSpectator(room);
        assertTrue(view.contains("R=red")); assertTrue(view.contains("B=blue"));
        var legend = view.substring(view.lastIndexOf('[') + 1, view.lastIndexOf(']')).split(", ");
        assertEquals(8, java.util.Arrays.stream(legend).map(entry -> entry.substring(0, 1)).distinct().count());
    }

    @Test
    void queryViewsDoNotExposePendingActionsOrChangeTheCheckpoint() {
        ArenaRoom room = started(rules(16, 8, false));
        room.submit(room.host(), 0, ArenaMatchWorld.Action.WEST, 1);
        byte[] before = ArenaRoomCheckpointCodec.encode(room.checkpoint());
        for (String view : List.of(ArenaMatchService.formatSpectator(room),
                ArenaMatchService.formatSpectator(room, 15, 15), ArenaMatchService.formatRooms(List.of(room), 1))) {
            assertFalse(view.toLowerCase(java.util.Locale.ROOT).contains("west"));
            assertFalse(view.contains(room.host().toString()));
            assertUntruncated(view);
        }
        assertArrayEquals(before, ArenaRoomCheckpointCodec.encode(room.checkpoint()));
    }

    @Test
    void coordinatesAreValidatedAgainstTheActualMapRatherThanOnlyTheWireMaximum() {
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(16, 8, false));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatSpectator(room, 16, 0));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatSpectator(room, 0, 127));
        assertUntruncated(ArenaMatchService.formatSpectator(room, 15, 15));
    }

    @Test
    void completeMaximumRosterHasStablePagesAndFitsSignedResponses() {
        ArenaRoom room = started(rules(128, 64, false));
        byte[] before = ArenaRoomCheckpointCodec.encode(room.checkpoint());
        List<String> slots = room.slots().stream().sorted().toList();
        List<String> seen = new ArrayList<>();
        for (int page = 1; page <= 8; page++) {
            String view = ArenaMatchService.formatRoster(room, page);
            assertTrue(view.startsWith("竞技席位 " + page + "/8 | " + room.id()));
            assertTrue(view.contains("revision " + room.revision()));
            assertTrue(view.contains("对局中，席位已锁定 | 已入座 64/64 | 房主 " + room.host()));
            List<String> rows = view.lines().skip(1).toList();
            assertEquals(8, rows.size());
            for (int row = 0; row < 8; row++) {
                String slot = slots.get((page - 1) * 8 + row);
                UUID occupant = room.seats().get(slot);
                assertEquals(slot + " | " + occupant + (occupant.equals(room.host()) ? " | 房主" : ""), rows.get(row));
                seen.add(slot);
            }
            assertUntruncated(view);
        }
        assertEquals(slots, seen);
        assertArrayEquals(before, ArenaRoomCheckpointCodec.encode(room.checkpoint()));
        for (int page : List.of(Integer.MIN_VALUE, 0, 9, Integer.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRoster(room, page));
    }

    @Test
    void lobbyRosterTracksAvailableSeatsMovesAndRemovalWithExactPageBounds() {
        ArenaRoom room = new ArenaRoom(id(1), id(2), rules(16, 16, false));
        List<String> slots = room.slots().stream().sorted().toList();
        String empty = ArenaMatchService.formatRoster(room, 1);
        assertTrue(empty.contains("等待加入 | 已入座 0/16 | 房主 " + room.host()));
        assertEquals(8, empty.lines().skip(1).filter(row -> row.endsWith(" | 空闲")).count());
        room.join(room.host(), slots.getLast());
        room.join(id(3), slots.getFirst());
        room.join(id(3), slots.get(8));
        assertTrue(ArenaMatchService.formatRoster(room, 1).contains(slots.getFirst() + " | 空闲"));
        String second = ArenaMatchService.formatRoster(room, 2);
        assertTrue(second.contains(slots.get(8) + " | " + id(3)));
        assertTrue(second.endsWith(slots.getLast() + " | " + room.host() + " | 房主"));
        room.kick(room.host(), id(3));
        assertTrue(ArenaMatchService.formatRoster(room, 2).contains(slots.get(8) + " | 空闲"));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRoster(room, 3));
        ArenaRoom small = new ArenaRoom(id(4), id(5), rules(16, 8, false));
        assertThrows(IllegalArgumentException.class, () -> ArenaMatchService.formatRoster(small, 2));
    }

    @Test
    void restoredAndFinishedRostersExposeNoIndividualInputStateAndNeverMutateCheckpoints() {
        ArenaRoom room = started(rules(16, 8, false));
        room.submit(room.host(), 0, ArenaMatchWorld.Action.WEST, 1);
        byte[] saved = ArenaRoomCheckpointCodec.encode(room.checkpoint());
        ArenaRoom recovered = ArenaRoom.restore(ArenaRoomCheckpointCodec.decode(saved), room.ruleset(), 0);
        String view = ArenaMatchService.formatRoster(recovered, 1);
        assertEquals(ArenaMatchService.formatRoster(room, 1), view);
        assertFalse(view.toLowerCase(java.util.Locale.ROOT).contains("west"));
        assertFalse(view.contains("动作"));
        assertFalse(view.contains("已提交"));
        assertArrayEquals(saved, ArenaRoomCheckpointCodec.encode(recovered.checkpoint()));
        for (int i = 0; i < 16; i++) recovered.expire(ArenaRoom.TURN_NANOS * (i + 1));
        assertTrue(recovered.finished());
        byte[] finished = ArenaRoomCheckpointCodec.encode(recovered.checkpoint());
        assertTrue(ArenaMatchService.formatRoster(recovered, 1).contains("已结束 | 已入座 8/8"));
        assertUntruncated(ArenaMatchService.formatRoster(recovered, 1));
        assertArrayEquals(finished, ArenaRoomCheckpointCodec.encode(recovered.checkpoint()));
    }

    private static void assertUntruncated(String view) {
        assertTrue(view.getBytes(StandardCharsets.UTF_8).length <= ArenaRelayPacket.MAX_RESPONSE_BYTES);
        assertEquals(view, PeerRelayResponse.bound(view, ArenaRelayPacket.MAX_RESPONSE_BYTES, "empty"));
        ArenaRelayPacket packet = ArenaRelayPacket.response("b", "a", id(901), id(902), view, 1, 30_001);
        assertEquals(view, ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(packet, new byte[32]),
                new byte[32], "a", Set.of("b")).response());
    }

    private static ArenaRoom started(ArenaRuleset rules) {
        ArenaRoom room = new ArenaRoom(id(1000), id(2000), rules);
        int index = 2000;
        for (String slot : room.slots()) room.join(id(index++), slot);
        room.start(room.host(), 0);
        return room;
    }

    private static ArenaRuleset rules(int dimension, int units, boolean namedTeams) {
        List<ArenaRuleset.Team> teams = new ArrayList<>();
        for (int team = 0; team < 8; team++) {
            List<ArenaRuleset.Cell> spawns = new ArrayList<>();
            for (int unit = 0; unit < units / 8; unit++)
                spawns.add(new ArenaRuleset.Cell(dimension - 8 + unit, dimension - 8 + team));
            String name = namedTeams && team < 2 ? List.of("red", "blue").get(team)
                    : "t" + team + "x".repeat(22);
            teams.add(new ArenaRuleset.Team(name, spawns));
        }
        DesignMetadata metadata = new DesignMetadata(new DesignId("n".repeat(32) + ":" + "d".repeat(95)),
                2, "999999.999999.999999", id(700), "query view fixture", List.of(), "",
                new DesignPermissions(true, true, Set.of()));
        ArenaRuleset rules = new ArenaRuleset(metadata, dimension, dimension, 16, units,
                new ArenaRuleset.Layout(List.of(), teams, List.of(new ArenaRuleset.Cell(dimension - 9, dimension - 1))),
                new ArenaRuleset.Victory(ArenaRuleset.Combination.ANY,
                        List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1))));
        DesignCodec codec = new DesignCodec();
        return (ArenaRuleset) codec.load(codec.writeEdited(rules, metadata.author()));
    }

    private static UUID id(long value) { return new UUID(0, value); }
}
