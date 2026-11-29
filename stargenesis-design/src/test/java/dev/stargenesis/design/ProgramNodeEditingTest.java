package dev.stargenesis.design;

import dev.stargenesis.api.sim.AgentId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgramNodeEditingTest {
    private static final UUID OWNER = new UUID(0, 93);
    private final DesignCodec codec = new DesignCodec();

    @Test
    void nodeIdentifiersKeepTheirBoundedAsciiGrammar() {
        for (String id : List.of("a", "a0_-:z", "n".repeat(64))) {
            Program.Node node = new Program.Node(id, Program.Operation.CONSTANT, Program.ValueType.NONE,
                    Program.ValueType.INTEGER, Map.of("value", "1"));
            assertEquals(id, node.id());
        }
        for (String id : java.util.Arrays.asList(null, "", "n".repeat(65), "A", "0a", "_a", "a.b",
                "a/b", "a\n", "a b", "界", "a" + (char) 0xd800))
            assertThrows(IllegalArgumentException.class, () -> new Program.Node(id, Program.Operation.CONSTANT,
                    Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "1")));
    }

    @Test
    void sensorChangeRetainsNodeIdentityTypesConsumersAndSavedVersion() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.preview(); editor.save(codec);
        Program saved = editor.saved();
        editor.updateParameters("sense_resource", Map.of("field", "inventory"));
        assertEquals(saved, editor.saved());
        assertEquals(saved.metadata(), editor.draft().metadata());
        assertEquals(saved.edges(), editor.draft().edges());
        assertEquals(saved.nodes().stream().map(Program.Node::id).toList(), editor.draft().nodes().stream().map(Program.Node::id).toList());
        assertEquals("ResourceValue[amount=7]", output(editor, "sense_resource"));
        assertThrows(IllegalStateException.class, () -> editor.save(codec));
        editor.preview();
        Program newSaved = (Program) codec.load(editor.save(codec));
        assertNotEquals(saved.metadata().hash(), newSaved.metadata().hash());
        assertEquals("inventory", newSaved.nodes().getFirst().parameters().get("field"));
    }

    @Test
    void directionChangesAreValidatedAsOnePatchAndChangeTheEmittedAction() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        String vector = editor.append(Program.Operation.VECTOR, List.of()).id();
        editor.append(Program.Operation.MOVE, List.of(vector));
        byte[] before = editor.encodeCheckpoint(codec);
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters(vector, Map.of("dx", "1")));
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        editor.updateParameters(vector, Map.of("dx", "1", "dy", "0"));
        assertEquals(Map.of("dx", 1L, "dy", 0L), execute(editor).commands().stream()
                .filter(c -> c.action().equals("move")).findFirst().orElseThrow().arguments());
        assertTrue(editor.undo());
        assertEquals(Map.of("dx", 0L, "dy", -1L), execute(editor).commands().stream()
                .filter(c -> c.action().equals("move")).findFirst().orElseThrow().arguments());
    }

    @Test
    void orderedRewiringChangesSubtractionAndSurvivesCodecAndCheckpointRoundTrips() {
        ProgramEditorSession editor = arithmetic();
        assertEquals("IntegerValue[value=13]", output(editor, "difference"));
        editor.replaceInputs("difference", List.of("right", "left"));
        assertEquals("IntegerValue[value=-13]", output(editor, "difference"));
        assertEquals("IntegerValue[value=13]", output(editor, "absolute"));
        editor = ProgramEditorSession.resume(OWNER, editor.encodeCheckpoint(codec), codec);
        editor.preview();
        Program saved = (Program) codec.load(editor.save(codec));
        assertEquals(List.of("right", "left"), saved.edges().stream().filter(e -> e.to().equals("difference")).map(Program.Edge::from).toList());
        assertEquals("IntegerValue[value=-13]", output(ProgramEditorSession.edit(OWNER, saved), "difference"));
    }

    @Test
    void invalidRewiringLeavesPreviewHistoryAndAllGraphBytesIntact() {
        ProgramEditorSession editor = arithmetic(); editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        for (List<String> inputs : List.of(List.of("missing", "right"), List.of("left", "left"),
                List.of("left"), List.of("difference", "right"), List.of("absolute", "right"))) {
            assertThrows(IllegalArgumentException.class, () -> editor.replaceInputs("difference", inputs));
            assertArrayEquals(before, editor.encodeCheckpoint(codec));
        }
        assertThrows(IllegalArgumentException.class, () -> editor.replaceInputs("left", List.of("right")));
        assertThrows(IllegalArgumentException.class, () -> editor.replaceInputs("unknown", List.of()));
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertDoesNotThrow(() -> editor.save(codec));

        ProgramEditorSession starter = ProgramEditorSession.create(OWNER);
        before = starter.encodeCheckpoint(codec);
        assertThrows(IllegalArgumentException.class, () -> starter.replaceInputs("harvest", List.of("harvest")));
        assertArrayEquals(before, starter.encodeCheckpoint(codec));
    }

    @Test
    void invalidParameterKeysValuesAndTypeChangesDoNotInvalidatePreview() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER); editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        for (Map<String, String> patch : List.of(Map.of("field", "x"), Map.of("field", "unsupported"),
                Map.of("command", "op"), Map.of("field", "inventory\n"), Map.<String, String>of())) {
            assertThrows(IllegalArgumentException.class, () -> editor.updateParameters("sense_resource", patch));
            assertArrayEquals(before, editor.encodeCheckpoint(codec));
        }
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters("harvest", Map.of("value", "1")));
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters("missing", Map.of("value", "1")));
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertDoesNotThrow(() -> editor.save(codec));
    }

    @Test
    void numericBooleanResourceAndBranchParametersKeepTheirTypedBounds() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        String integer = editor.append(Program.Operation.CONSTANT, List.of()).id();
        editor.updateParameters(integer, Map.of("value", Long.toString(Long.MIN_VALUE)));
        assertEquals("IntegerValue[value=" + Long.MIN_VALUE + "]", output(editor, integer));
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters(integer, Map.of("value", "9223372036854775808")));
        editor.cycleParameters();
        String resource = editor.append(Program.Operation.CONSTANT, List.of()).id();
        editor.updateParameters(resource, Map.of("value", "32"));
        assertEquals("ResourceValue[amount=32]", output(editor, resource));
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters(resource, Map.of("value", "-1")));
        editor.cycleParameters();
        String bool = editor.append(Program.Operation.CONSTANT, List.of()).id();
        editor.updateParameters(bool, Map.of("value", "false"));
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters(bool, Map.of("value", "yes")));
        String select = editor.append(Program.Operation.SELECT, List.of(bool)).id();
        editor.updateParameters(select, Map.of("true_value", "99", "false_value", "17"));
        assertEquals("IntegerValue[value=17]", output(editor, select));
        String clamp = editor.append(Program.Operation.CLAMP, List.of(select)).id();
        editor.updateParameters(clamp, Map.of("min", "100", "max", "200"));
        assertEquals("IntegerValue[value=100]", output(editor, clamp));
        assertThrows(IllegalArgumentException.class, () -> editor.updateParameters(clamp, Map.of("max", "99")));
        String comparison = editor.append(Program.Operation.COMPARE, List.of(clamp)).id();
        editor.updateParameters(comparison, Map.of("operator", "GE", "value", "100"));
        assertEquals("BooleanValue[value=true]", output(editor, comparison));
        String direction = editor.append(Program.Operation.VECTOR_SELECT, List.of(comparison)).id();
        editor.updateParameters(direction, Map.of("true_dx", "0", "true_dy", "-1", "false_dx", "-1", "false_dy", "0"));
        assertEquals("VectorValue[dx=0, dy=-1]", output(editor, direction));
    }

    @Test
    void undoRestoresBothEditsAfterResumeAndSameValueEditsDoNotConsumeHistory() {
        ProgramEditorSession editor = arithmetic(); editor.preview();
        byte[] original = editor.encodeCheckpoint(codec);
        editor.updateParameters("left", Map.of("value", "19"));
        editor.replaceInputs("difference", List.of("left", "right"));
        assertArrayEquals(original, editor.encodeCheckpoint(codec));
        editor.updateParameters("left", Map.of("value", "30"));
        editor.replaceInputs("difference", List.of("right", "left"));
        assertEquals("IntegerValue[value=-24]", output(editor, "difference"));
        editor = ProgramEditorSession.resume(OWNER, editor.encodeCheckpoint(codec), codec);
        assertTrue(editor.undo()); assertEquals("IntegerValue[value=24]", output(editor, "difference"));
        assertTrue(editor.undo()); assertEquals("IntegerValue[value=13]", output(editor, "difference"));
        assertFalse(editor.undo());
        ProgramEditorSession restored = editor;
        assertThrows(IllegalStateException.class, () -> restored.save(codec));
    }

    @Test
    void editingCannotAcquireAnotherPlayersProgram() {
        ProgramEditorSession editor = arithmetic();
        UUID other = new UUID(0, 94);
        assertThrows(SecurityException.class, () -> ProgramEditorSession.edit(other, editor.saved()));
        assertThrows(SecurityException.class, () -> ProgramEditorSession.resume(other, editor.encodeCheckpoint(codec), codec));
    }

    private ProgramEditorSession arithmetic() {
        var metadata = ProgramEditorSession.create(OWNER).draft().metadata();
        Program program = new Program(metadata, List.of(
                new Program.Node("left", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "19")),
                new Program.Node("right", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "6")),
                new Program.Node("difference", Program.Operation.SUBTRACT, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()),
                new Program.Node("absolute", Program.Operation.ABS, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of())),
                List.of(new Program.Edge("left", "difference"), new Program.Edge("right", "difference"),
                        new Program.Edge("difference", "absolute")), 64);
        return ProgramEditorSession.edit(OWNER, (Program) codec.load(codec.writeEdited(program, OWNER)));
    }

    private static String output(ProgramEditorSession editor, String node) {
        return execute(editor).trace().stream().filter(e -> e.nodeId().equals(node)).findFirst().orElseThrow().output();
    }

    private static ProgramExecutionResult execute(ProgramEditorSession editor) {
        AgentId actor = new AgentId(OWNER);
        ProgramWorldView view = new ProgramWorldView(1, 1, 0, 0, List.of(new ProgramWorldView.Cell(0, 0, false, 5)),
                Map.of(actor, new ProgramWorldView.Agent(actor, 0, 0, 7)));
        ProgramExecutionSession execution = new ProgramExecutionSession(new ProgramCompiler().compile(editor.draft()), view, actor);
        execution.continueUntilPause();
        assertEquals("COMPLETED", execution.result().status());
        return execution.result();
    }
}
