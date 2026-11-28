package dev.stargenesis.design;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ProgramEditorSessionTest {
    private static final UUID OWNER = new UUID(0, 31);
    private static final UUID OTHER = new UUID(0, 32);
    private final DesignCodec codec = new DesignCodec();

    @Test void typedGraphCanBeExtendedPreviewedSavedAndRun() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        assertEquals(2, editor.draft().nodes().size());
        assertEquals(Program.Operation.values().length, editor.operations().size());
        editor.append(Program.Operation.SENSE, List.of());
        Program.Node wait = editor.append(Program.Operation.WAIT, List.of());
        assertEquals(Program.ValueType.NONE, wait.inputType());
        assertEquals(4, editor.preview().instructions().size());
        String saved = editor.save(codec);
        Program verified = (Program) codec.load(saved);
        assertEquals(4, verified.nodes().size());
        assertFalse(editor.hasUnsavedChanges());
        assertFalse(editor.canUndo());
    }

    @Test void appendChecksInputCountAndTypesBeforeChangingGraph() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        int nodes = editor.draft().nodes().size();
        assertThrows(IllegalArgumentException.class, () -> editor.append(Program.Operation.MOVE, List.of("sense_resource")));
        assertThrows(IllegalArgumentException.class, () -> editor.append(Program.Operation.ADD, List.of("sense_resource", "harvest")));
        assertEquals(nodes, editor.draft().nodes().size());
        assertFalse(editor.canUndo());
    }

    @Test void removingNodeRemovesItsDependentsAndUndoRestoresGraph() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.append(Program.Operation.SENSE, List.of());
        Program.Node output = editor.append(Program.Operation.WAIT, List.of());
        assertEquals(4, editor.draft().nodes().size());
        editor.remove("sense_resource");
        assertEquals(2, editor.draft().nodes().size());
        assertEquals(Program.Operation.SENSE, editor.draft().nodes().getFirst().operation());
        assertTrue(editor.undo());
        assertEquals(4, editor.draft().nodes().size());
        assertTrue(editor.draft().nodes().stream().anyMatch(node -> node.id().equals(output.id())));
    }

    @Test void checkpointRestoresDraftUndoAndCompilePreviewAndRejectsForeignActorOrTampering() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.append(Program.Operation.SENSE, List.of());
        editor.preview();
        byte[] checkpoint = editor.encodeCheckpoint(codec);
        ProgramEditorSession resumed = ProgramEditorSession.resume(OWNER, checkpoint, codec);
        assertTrue(resumed.hasUnsavedChanges());
        assertTrue(resumed.canUndo());
        assertEquals(editor.draft().nodes(), resumed.draft().nodes());
        assertEquals(editor.draft().edges(), resumed.draft().edges());
        assertEquals(editor.parameterChoice(), resumed.parameterChoice());
        assertThrows(SecurityException.class, () -> ProgramEditorSession.resume(OTHER, checkpoint, codec));
        byte[] damaged = checkpoint.clone();
        damaged[damaged.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> ProgramEditorSession.resume(OWNER, damaged, codec));
    }

    @Test void saveRequiresPreviewOfCurrentGraph() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.preview();
        editor.append(Program.Operation.SENSE, List.of());
        assertThrows(IllegalStateException.class, () -> editor.save(codec));
        assertTrue(editor.preview().instructions().size() > 2);
        assertDoesNotThrow(() -> editor.save(codec));
    }

    @Test void parameterTemplatesPersistAndNodeBudgetIsEnforced() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.cycleParameters();
        ProgramEditorSession resumed = ProgramEditorSession.resume(OWNER, editor.encodeCheckpoint(codec), codec);
        assertEquals(1, resumed.parameterChoice());

        int limit = Math.min(ProgramEditorSession.MAX_EDITOR_NODES, resumed.draft().maxInstructionsPerStep());
        for (int index = resumed.draft().nodes().size(); index < limit; index++)
            resumed.append(Program.Operation.SENSE, List.of());
        assertEquals(limit, resumed.draft().nodes().size());
        assertThrows(IllegalStateException.class, () -> resumed.append(Program.Operation.WAIT, List.of()));
    }

    @Test void fullGraphKeepsBoundedRecentUndoAndPreviewAcrossCheckpointRecovery() {
        Program template = ProgramEditorSession.create(OWNER).draft();
        var nodes = java.util.stream.IntStream.range(0, 256).mapToObj(i -> new Program.Node(
                "n_" + "x".repeat(55) + i, Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER,
                java.util.Map.of("value", Long.toString(Long.MAX_VALUE - i)))).toList();
        Program large = (Program) codec.load(codec.writeEdited(new Program(template.metadata(), nodes, List.of(), 128), OWNER));
        var editor = ProgramEditorSession.edit(OWNER, large);
        String id = nodes.getLast().id();
        for (int i = 1; i <= 40; i++) {
            editor.updateParameters(id, java.util.Map.of("value", Integer.toString(i)));
            assertTrue(editor.encodeCheckpoint(codec).length <= ProgramEditorSession.MAX_CHECKPOINT_BYTES);
        }
        assertEquals(256, editor.preview().instructions().size());
        byte[] checkpoint = editor.encodeCheckpoint(codec);
        var recovered = ProgramEditorSession.resume(OWNER, checkpoint, codec);
        assertArrayEquals(checkpoint, recovered.encodeCheckpoint(codec));
        assertEquals(128, recovered.draft().maxInstructionsPerStep());
        assertEquals("40", recovered.draft().nodes().getLast().parameters().get("value"));
        int undos = 0;
        while (recovered.undo()) {
            undos++;
            assertEquals(Integer.toString(40 - undos), recovered.draft().nodes().getLast().parameters().get("value"));
        }
        assertTrue(undos > 0 && undos < ProgramEditorSession.MAX_UNDO_STEPS, "long documents retain the newest history within 1 MiB");
        var saveable = ProgramEditorSession.resume(OWNER, checkpoint, codec);
        assertEquals("40", ((Program) codec.load(saveable.save(codec))).nodes().getLast().parameters().get("value"));
        assertEquals(Long.toString(Long.MAX_VALUE - 255), large.nodes().getLast().parameters().get("value"));
    }

    @Test void editorCanReachFormatNodeLimitWithinItsInstructionBudgetAndResumeUndo() {
        Program starter = ProgramEditorSession.create(OWNER).draft();
        var editor = ProgramEditorSession.edit(OWNER, new Program(starter.metadata(), starter.nodes(), starter.edges(), 256));
        for (int i = 2; i < 256; i++) editor.append(Program.Operation.SENSE, List.of());
        var full = editor.draft();
        assertThrows(IllegalStateException.class, () -> editor.append(Program.Operation.WAIT, List.of()));
        assertEquals(full, editor.draft());
        var restored = ProgramEditorSession.resume(OWNER, editor.encodeCheckpoint(codec), codec);
        assertEquals(256, restored.draft().nodes().size());
        assertTrue(restored.undo()); assertEquals(255, restored.draft().nodes().size());
        assertEquals(256, restored.draft().maxInstructionsPerStep());
    }

}
