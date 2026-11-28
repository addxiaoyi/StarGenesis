package dev.stargenesis.design;

import dev.stargenesis.api.design.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class EditorCheckpointBudgetTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final int LIMIT = 1_048_576;
    private final DesignCodec codec = new DesignCodec();
    private final ModuleCatalog catalog = ModuleCatalog.standard();
    private final BlueprintBudget budget = BlueprintBudget.standard();

    @Test
    void largeBlueprintRemainsRecoverableAfterHistoryFillsAndRetainsNewestUndos() {
        Blueprint initial = largeBlueprint();
        BlueprintEditorSession editor = BlueprintEditorSession.edit(OWNER, initial, catalog, budget);
        List<String> previous = new ArrayList<>();
        String component = initial.components().getLast().id();
        for (int i = 0; i < 40; i++) {
            previous.add(codec.writeEdited(editor.draft(), OWNER));
            editor.rotate(component);
            byte[] checkpoint = editor.encodeCheckpoint(codec);
            assertTrue(checkpoint.length <= LIMIT);
            editor = BlueprintEditorSession.restoreCheckpoint(OWNER, checkpoint, codec, catalog, budget);
            assertArrayEquals(checkpoint, editor.encodeCheckpoint(codec));
        }
        assertTrue(editor.preview().canSave());
        byte[] preview = editor.encodeCheckpoint(codec);
        Blueprint expected = (Blueprint) codec.load(codec.writeEdited(editor.draft(), OWNER));
        var saveCopy = BlueprintEditorSession.restoreCheckpoint(OWNER, preview, codec, catalog, budget);
        assertEquals(expected, codec.load(saveCopy.save(codec)));
        assertFalse(saveCopy.canUndo());
        int count = 0;
        while (editor.undo()) {
            assertEquals(previous.get(previous.size() - ++count), codec.writeEdited(editor.draft(), OWNER));
            assertTrue(editor.encodeCheckpoint(codec).length <= LIMIT);
        }
        assertTrue(count > 0 && count < BlueprintEditorSession.MAX_UNDO_STEPS);
    }

    @Test
    void largeArenaPreviewTrimsOnlyOldestHistoryAndCanResumeSaveAndUndo() {
        ArenaRuleset initial = largeArena();
        ArenaRulesetEditorSession editor = ArenaRulesetEditorSession.edit(OWNER, initial);
        List<String> previous = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            previous.add(codec.writeEdited(editor.draft(), OWNER));
            editor.adjustDuration(i % 2 == 0 ? 1 : -1);
            byte[] checkpoint = editor.encodeCheckpoint(codec);
            assertTrue(checkpoint.length <= LIMIT);
            editor = ArenaRulesetEditorSession.resume(OWNER, checkpoint, codec);
            assertArrayEquals(checkpoint, editor.encodeCheckpoint(codec));
        }
        byte[] beforePreview = editor.encodeCheckpoint(codec);
        assertTrue(editor.preview().valid());
        byte[] preview = editor.encodeCheckpoint(codec);
        assertTrue(preview.length <= LIMIT);
        // A full preview costs another document, so at least one older undo must make room.
        assertTrue(preview.length < beforePreview.length + bytes(codec.writeEdited(editor.draft(), OWNER)));
        ArenaRuleset expected = (ArenaRuleset) codec.load(codec.writeEdited(editor.draft(), OWNER));
        var saveCopy = ArenaRulesetEditorSession.resume(OWNER, preview, codec);
        assertEquals(expected, codec.load(saveCopy.save(codec)));
        assertFalse(saveCopy.canUndo());
        int count = 0;
        while (editor.undo()) {
            assertEquals(previous.get(previous.size() - ++count), codec.writeEdited(editor.draft(), OWNER));
            assertTrue(editor.encodeCheckpoint(codec).length <= LIMIT);
        }
        assertTrue(count > 0 && count < ArenaRulesetEditorSession.MAX_UNDO_STEPS);
    }

    @Test
    void unchangedArenaActionsPreservePreviewAndRealUndoAcrossRecovery() {
        var editor = ArenaRulesetEditorSession.edit(OWNER, largeArena());
        editor.adjustDuration(1);
        editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        editor.adjustWidth(0);
        editor.adjustHeight(0);
        editor.adjustDuration(0);
        editor.adjustUnitBudget(0);
        editor.putSpawn("team0", 1, new ArenaRuleset.Cell(0, 0));
        editor.setVictoryMode(editor.draft().victory().combination());
        editor.setVictoryThreshold(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1);
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertDoesNotThrow(() -> ArenaRulesetEditorSession.resume(OWNER, before, codec).save(codec));
        assertTrue(editor.undo());
        assertEquals(editor.saved(), editor.draft());
        assertFalse(editor.undo());
    }

    @Test
    void physicallyInvalidBlueprintDraftCanStillBeCheckpointedAndUndone() {
        var editor = BlueprintEditorSession.edit(OWNER, largeBlueprint(), catalog, budget);
        String component = editor.draft().components().getLast().id();
        editor.move(component, -16, -16, -16);
        assertFalse(editor.preview().canSave());
        var restored = BlueprintEditorSession.restoreCheckpoint(OWNER, editor.encodeCheckpoint(codec), codec, catalog, budget);
        assertFalse(restored.preview().canSave());
        assertThrows(IllegalArgumentException.class, () -> restored.save(codec));
        assertTrue(restored.undo());
        assertTrue(restored.preview().canSave());
        assertEquals(restored.saved(), codec.load(restored.save(codec)));
    }

    @Test
    void invalidArenaDraftCanStillBeCheckpointedCorrectedAndSaved() {
        var editor = ArenaRulesetEditorSession.edit(OWNER, largeArena());
        editor.adjustWidth(-1);
        assertFalse(editor.preview().valid());
        var restored = ArenaRulesetEditorSession.resume(OWNER, editor.encodeCheckpoint(codec), codec);
        assertFalse(restored.preview().valid());
        assertThrows(IllegalArgumentException.class, () -> restored.save(codec));
        restored.adjustWidth(1);
        assertTrue(restored.preview().valid());
        assertEquals(restored.saved(), codec.load(restored.save(codec)));
    }

    @Test
    void unchangedVictoryThresholdPreservesConditionOrderAndPreview() {
        var editor = ArenaRulesetEditorSession.edit(OWNER, largeArena());
        editor.setVictoryThreshold(ArenaRuleset.Metric.OBJECTIVE_POINTS, 1);
        editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        editor.setVictoryThreshold(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1);
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertDoesNotThrow(() -> editor.save(codec));
    }

    @Test
    void previewMakesRoomForItsHashWhenResumingAnAlmostFullLegacyBlueprintCheckpoint() throws Exception {
        Blueprint original = largeBlueprint();
        DesignMetadata metadata = original.metadata();
        int withoutSource = bytes(codec.write(original)) - 512 * 6;
        for (int undoCount = 32; undoCount > 0; undoCount--) {
            // Construct the documented legacy wire format with less than 68 bytes left for the preview hash.
            int documentBytes = (LIMIT - 57 - 4 * undoCount) / (undoCount + 2);
            int sourceBytes = documentBytes - withoutSource;
            if (sourceBytes < 1 || sourceBytes / 6 + sourceBytes % 6 > 512) continue;
            String source = "\u0001".repeat(sourceBytes / 6) + "a".repeat(sourceBytes % 6);
            var padded = new Blueprint(new DesignMetadata(metadata.id(), metadata.schemaVersion(), metadata.version(), OWNER,
                    source, metadata.dependencies(), "", metadata.permissions()), original.components(), original.connections());
            byte[] document = codec.writeEdited(padded, OWNER).getBytes(StandardCharsets.UTF_8);
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(0x53474531);
                output.writeInt(36);
                output.write(OWNER.toString().getBytes(StandardCharsets.UTF_8));
                output.writeInt(undoCount);
                for (int i = 0; i < undoCount + 2; i++) {
                    output.writeInt(document.length);
                    output.write(document);
                    if (i == 1) output.writeBoolean(false);
                }
            }
            byte[] checkpoint = bytes.toByteArray();
            assertTrue(checkpoint.length <= LIMIT && checkpoint.length + 68 > LIMIT);
            var editor = BlueprintEditorSession.restoreCheckpoint(OWNER, checkpoint, codec, catalog, budget);
            assertArrayEquals(checkpoint, editor.encodeCheckpoint(codec));
            assertTrue(editor.preview().canSave());
            byte[] preview = editor.encodeCheckpoint(codec);
            assertTrue(preview.length < checkpoint.length);
            var restored = BlueprintEditorSession.restoreCheckpoint(OWNER, preview, codec, catalog, budget);
            assertEquals(codec.load(new String(document, StandardCharsets.UTF_8)), codec.load(restored.save(codec)));
            int remaining = 0;
            while (editor.undo()) remaining++;
            assertEquals(undoCount - 1, remaining);
            return;
        }
        fail("Fixture must cover the legacy preview boundary");
    }

    private Blueprint largeBlueprint() {
        List<Blueprint.Component> components = new ArrayList<>();
        List<Blueprint.Connection> connections = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String id = "module_" + "x".repeat(55) + String.format(Locale.ROOT, "%02d", i);
            components.add(new Blueprint.Component(id, i == 0 ? ModuleCatalog.CORE_TYPE : "genesis:frame", i % 4, i / 4, 0, 0));
            if (i > 0) connections.add(new Blueprint.Connection(components.get(i - 1).id(), id));
        }
        for (int gap = 2; connections.size() < 64; gap++) {
            for (int i = 0; i + gap < components.size() && connections.size() < 64; i++) {
                connections.add(new Blueprint.Connection(components.get(i).id(), components.get(i + gap).id()));
            }
        }
        Blueprint result = new Blueprint(metadata(1), components, connections);
        new BlueprintAnalyzer(catalog, budget).requireValid(result);
        return (Blueprint) codec.load(codec.writeEdited(result, OWNER));
    }

    private ArenaRuleset largeArena() {
        List<ArenaRuleset.Cell> obstacles = new ArrayList<>();
        for (int y = 100; y < 116; y++) for (int x = 96; x < 128; x++) obstacles.add(new ArenaRuleset.Cell(x, y));
        List<ArenaRuleset.Team> teams = new ArrayList<>();
        List<ArenaRuleset.Cell> objectives = new ArrayList<>();
        for (int y = 0; y < 8; y++) {
            List<ArenaRuleset.Cell> spawns = new ArrayList<>();
            for (int x = 0; x < 8; x++) spawns.add(new ArenaRuleset.Cell(x, y));
            teams.add(new ArenaRuleset.Team("team" + y, spawns));
            objectives.add(new ArenaRuleset.Cell(8, y));
            objectives.add(new ArenaRuleset.Cell(9, y));
        }
        ArenaRuleset result = new ArenaRuleset(metadata(2), 128, 128, 12, 64,
                new ArenaRuleset.Layout(obstacles, teams, objectives), new ArenaRuleset.Victory(ArenaRuleset.Combination.ANY,
                List.of(new ArenaRuleset.Condition(ArenaRuleset.Metric.CONTROLLED_OBJECTIVES, 1))));
        new ArenaRulesetValidator().requireValid(result);
        return (ArenaRuleset) codec.load(codec.writeEdited(result, OWNER));
    }

    private static DesignMetadata metadata(int schema) {
        List<DesignDependency> dependencies = new ArrayList<>();
        Set<UUID> editors = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            dependencies.add(new DesignDependency(new DesignId("n".repeat(32) + ":" + "d".repeat(93)
                    + String.format(Locale.ROOT, "%02d", i)), "999999.999999.999999", "0".repeat(64)));
            editors.add(new UUID(0, i + 2));
        }
        return new DesignMetadata(new DesignId("test:large"), schema, "1.0.0", OWNER, "\u0001".repeat(512),
                dependencies, "", new DesignPermissions(true, true, editors));
    }

    private static int bytes(String text) { return text.getBytes(StandardCharsets.UTF_8).length; }
}
