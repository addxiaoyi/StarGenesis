package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaSpawnEditTest {
    private static final UUID PLAYER = new UUID(0, 42);
    private static final List<String> TEAMS = List.of("red", "blue", "green", "yellow", "cyan", "white", "orange", "purple");
    private final DesignCodec codec = new DesignCodec();

    @Test
    void commandsBuildAllEightTeamsAnd64SeatsWithoutChangingSavedDesign() throws Exception {
        var editor = fullEditor();
        assertEquals(4, spawnCount(editor.saved()));
        assertEquals(64, spawnCount(editor.draft()));
        assertEquals(TEAMS, editor.draft().layout().teams().stream().map(ArenaRuleset.Team::id).toList());
        assertTrue(editor.preview().valid());
        var recovered = ArenaRulesetEditorSession.resume(PLAYER, editor.encodeCheckpoint(codec), codec);
        assertEquals(64, spawnCount(recovered.draft()));
        assertEquals(4, spawnCount(recovered.saved()));
        var saved = (ArenaRuleset) codec.load(recovered.save(codec));
        assertEquals(64, spawnCount(saved));
        assertEquals(editor.draft().layout(), saved.layout());
        assertEquals(editor.saved().metadata().dependencies(), saved.metadata().dependencies());
    }

    @Test
    void paletteCoversEveryActualSlotAndAppendSlotAndTargetsLastTeam() throws Exception {
        var editor = fullEditor();
        var tools = ArenaMapTool.all(editor.draft());
        assertEquals(74, tools.size());
        assertEquals(2, Math.ceilDiv(tools.size(), ArenaMapTool.PAGE_SIZE));
        assertEquals(64, tools.stream().filter(tool -> tool.existingCell(editor.draft()) != null).count());
        assertEquals(74, tools.stream().distinct().count());
        assertThrows(UnsupportedOperationException.class, () -> tools.add(ArenaMapTool.OBSTACLE));
        var tool = tools.stream().filter(value -> value.team().equals("purple") && value.slot() == 8).findFirst().orElseThrow();
        assertEquals(new ArenaRuleset.Cell(15, 3), tool.existingCell(editor.draft()));
        tool.apply(editor, new ArenaRuleset.Cell(10, 10));
        assertEquals(new ArenaRuleset.Cell(10, 10), editor.draft().layout().teams().getLast().spawns().getLast());
        assertEquals(new ArenaRuleset.Cell(0, 0), editor.draft().layout().teams().getFirst().spawns().getFirst());
        assertEquals(tool, ArenaMapTool.all(editor.draft()).stream().filter(tool::equals).findFirst().orElseThrow());
        assertTrue(editor.preview().valid());
    }

    @Test
    void removalRenumbersAndUndoSurvivesCheckpointWithSavedDataIntact() throws Exception {
        var editor = fullEditor();
        String saved = codec.writeEdited(editor.saved(), PLAYER);
        var original = editor.draft().layout();
        remove(editor, "purple", 3);
        var spawns = editor.draft().layout().teams().getLast().spawns();
        assertEquals(7, spawns.size());
        assertEquals(new ArenaRuleset.Cell(11, 3), spawns.get(2));
        var restored = ArenaRulesetEditorSession.resume(PLAYER, editor.encodeCheckpoint(codec), codec);
        assertTrue(restored.undo());
        assertEquals(original, restored.draft().layout());
        assertEquals(saved, codec.writeEdited(restored.saved(), PLAYER));
        for (int n = 8; n > 0; n--) remove(restored, "purple", n);
        assertEquals(7, restored.draft().layout().teams().size());
        assertTrue(ArenaMapTool.all(restored.draft()).stream().noneMatch(tool -> tool.team().equals("purple")));
        assertTrue(restored.undo());
        assertEquals(8, restored.draft().layout().teams().size());
    }

    @Test
    void structuralFailuresPreserveDraftHistoryAndPreview() throws Exception {
        var editor = fullEditor();
        editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        for (String[] args : List.of(new String[]{"arena", "spawn", "ninth", "1", "10", "10"},
                new String[]{"arena", "spawn", "green", "10", "10", "10"},
                new String[]{"arena", "spawn", "green", "3", "16", "0"},
                new String[]{"arena", "spawn", "green", "3", "0", "1"},
                new String[]{"arena", "spawn", "remove", "absent", "1"},
                new String[]{"arena", "spawn", "remove", "green", "9"})) {
            assertThrows(IllegalArgumentException.class, () -> ArenaSpawnEdit.parse(args).apply(editor));
            assertArrayEquals(before, editor.encodeCheckpoint(codec));
        }
        assertDoesNotThrow(() -> editor.save(codec));
    }

    @Test
    void malformedCommandsRejectUnboundedNumbersNamesAndArgumentCounts() {
        for (String command : List.of("arena spawn", "arena spawn green 1 1", "arena spawn green 1 1 1 extra",
                "arena spawn Green 1 1 1", "arena spawn aaaaaaaaaaaaaaaaaaaaaaaaa 1 1 1",
                "arena spawn green 0 1 1", "arena spawn green 17 1 1", "arena spawn green 01 1 1",
                "arena spawn green 1 -1 0", "arena spawn green 1 128 0", "arena spawn green 1 +1 0",
                "arena spawn green 1 9999999999999999 0", "arena spawn remove green", "arena unknown green 1 1 1"))
            assertThrows(IllegalArgumentException.class, () -> ArenaSpawnEdit.parse(command.split(" ")), command);
        assertEquals("remove", ArenaSpawnEdit.parse("arena spawn remove 1 127 127".split(" ")).team());
        assertEquals("a_2-b", ArenaSpawnEdit.parse("arena spawn a_2-b 16 0 0".split(" ")).team());
    }

    @Test
    void minimumTeamsAndMaximumTeamSlotsRemainEnforced() throws Exception {
        var editor = editor();
        remove(editor, "red", 2);
        byte[] before = editor.encodeCheckpoint(codec);
        assertThrows(IllegalArgumentException.class, () -> remove(editor, "red", 1));
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        editor.adjustUnitBudget(60);
        editor.adjustDuration(-1100);
        for (int slot = 2; slot <= 16; slot++) put(editor, "red", slot, slot - 1, 0);
        assertEquals(16, editor.draft().layout().teams().getFirst().spawns().size());
        assertEquals(16, ArenaMapTool.all(editor.draft()).stream().filter(tool -> tool.team().equals("red")).count());
        assertTrue(editor.preview().valid());
        assertThrows(IllegalArgumentException.class, () -> editor.putSpawn("red", 17, new ArenaRuleset.Cell(1, 1)));
        assertTrue(editor.preview().valid());
    }

    @Test
    void temporaryBudgetOrOverlapIssuesRemainDraftOnlyUntilCorrected() throws Exception {
        var editor = editor();
        String original = codec.writeEdited(editor.saved(), PLAYER);
        put(editor, "green", 1, 2, 2);
        assertFalse(editor.preview().valid());
        assertThrows(IllegalArgumentException.class, () -> editor.save(codec));
        var restored = ArenaRulesetEditorSession.resume(PLAYER, editor.encodeCheckpoint(codec), codec);
        assertEquals(original, codec.writeEdited(restored.saved(), PLAYER));
        restored.adjustUnitBudget(1);
        assertTrue(restored.preview().valid());
        put(restored, "green", 1, 15, 15);
        assertTrue(restored.preview().issues().stream().anyMatch(issue -> issue.contains("overlaps")));
        assertThrows(IllegalArgumentException.class, () -> restored.save(codec));
        assertEquals(original, codec.writeEdited(restored.saved(), PLAYER));
        assertTrue(restored.undo());
        assertTrue(restored.preview().valid());
        assertEquals(5, spawnCount((ArenaRuleset) codec.load(restored.save(codec))));
    }

    private ArenaRulesetEditorSession fullEditor() throws Exception {
        var editor = editor();
        editor.adjustUnitBudget(60);
        editor.adjustDuration(-1100);
        for (int team = 0; team < TEAMS.size(); team++) for (int slot = 1; slot <= 8; slot++) {
            int index = team * 8 + slot - 1;
            put(editor, TEAMS.get(team), slot, index % 16, index / 16);
        }
        return editor;
    }

    private ArenaRulesetEditorSession editor() throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return ArenaRulesetEditorSession.create(PLAYER, (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8)));
        }
    }

    private static int spawnCount(ArenaRuleset arena) {
        return arena.layout().teams().stream().mapToInt(team -> team.spawns().size()).sum();
    }

    private static void put(ArenaRulesetEditorSession editor, String team, int slot, int x, int y) {
        ArenaSpawnEdit.parse(new String[]{"arena", "spawn", team, String.valueOf(slot), String.valueOf(x), String.valueOf(y)}).apply(editor);
    }

    private static void remove(ArenaRulesetEditorSession editor, String team, int slot) {
        ArenaSpawnEdit.parse(new String[]{"arena", "spawn", "remove", team, String.valueOf(slot)}).apply(editor);
    }
}
