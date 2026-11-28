package dev.stargenesis.design;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.stargenesis.api.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class DesignOutputBudgetTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final String ONE = "0".repeat(127) + "1";
    private final DesignCodec codec = new DesignCodec();

    @ParameterizedTest @ValueSource(ints = {1, 32, 64})
    void sealingAndEditingRejectOutputThatTheSameCodecCannotLoad(int excess) {
        Program program = programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES + excess);
        ObjectNode unsigned = new ObjectMapper().valueToTree(program);
        unsigned.put("kind", "PROGRAM");
        String input = unsigned.toString();
        assertEquals(DesignCodec.MAX_DOCUMENT_BYTES + excess - 64, bytes(input));
        assertTrue(bytes(input) <= DesignCodec.MAX_DOCUMENT_BYTES);
        assertThrows(DesignValidationException.class, () -> codec.seal(input));
        assertThrows(DesignValidationException.class, () -> codec.writeEdited(program, OWNER));
    }

    @Test
    void exactSignedUtf8LimitRoundTripsWithoutChangingCanonicalBytes() {
        String sealed = codec.writeEdited(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES), OWNER);
        assertEquals(DesignCodec.MAX_DOCUMENT_BYTES, bytes(sealed));
        assertTrue(sealed.length() < bytes(sealed));
        assertEquals(sealed, codec.write(codec.load(sealed)));
    }

    @Test
    void rejectedParameterGrowthPreservesDraftSavedProgramAndExistingUndo() {
        Program initial = sealed(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES - 1));
        var editor = ProgramEditorSession.edit(OWNER, initial);
        String id = initial.nodes().getLast().id();
        editor.updateParameters(id, Map.of("true_dx", "\u0660" + ONE.substring(1)));
        Program committed = editor.draft();
        byte[] before = editor.encodeCheckpoint(codec);
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThrows(DesignValidationException.class,
                    () -> editor.updateParameters(id, Map.of("true_dx", "\u0660\u0660" + ONE.substring(2))));
            assertSame(committed, editor.draft());
            assertSame(initial, editor.saved());
            assertArrayEquals(before, editor.encodeCheckpoint(codec));
        }
        var restored = ProgramEditorSession.resume(OWNER, before, codec);
        assertArrayEquals(before, restored.encodeCheckpoint(codec));
        assertTrue(editor.undo());
        assertEquals(initial, editor.draft());
        assertFalse(editor.undo());
        assertTrue(restored.undo());
        assertEquals(initial, restored.draft());
    }

    @Test
    void rejectedGrowthPreservesCompilePreviewAndAllowsSavingOriginalDraft() {
        Program initial = sealed(programAtSize(256, DesignCodec.MAX_DOCUMENT_BYTES));
        var editor = ProgramEditorSession.edit(OWNER, initial);
        editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        assertThrows(DesignValidationException.class, () -> editor.updateParameters(initial.nodes().getLast().id(),
                Map.of("true_dx", "\u0660" + ONE.substring(1))));
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertEquals(initial, codec.load(editor.save(codec)));
        assertEquals(initial, codec.load(ProgramEditorSession.resume(OWNER, before, codec).save(codec)));
    }

    @Test
    void rejectedAppendLeavesNodeCountAndPreviewRecoverable() {
        Program initial = sealed(programAtSize(255, DesignCodec.MAX_DOCUMENT_BYTES));
        var editor = ProgramEditorSession.edit(OWNER, initial);
        editor.preview();
        byte[] before = editor.encodeCheckpoint(codec);
        assertThrows(DesignValidationException.class, () -> editor.append(Program.Operation.WAIT, List.of()));
        assertSame(initial, editor.draft());
        assertEquals(255, editor.draft().nodes().size());
        assertArrayEquals(before, editor.encodeCheckpoint(codec));
        assertEquals(initial, codec.load(editor.save(codec)));
    }

    private Program sealed(Program program) { return (Program) codec.load(codec.writeEdited(program, OWNER)); }
    private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    /** Arabic zero is a valid decimal digit and adds exactly one UTF-8 byte to a numeric parameter. */
    private Program programAtSize(int count, int signedBytes) {
        List<DesignDependency> dependencies = new ArrayList<>();
        Set<UUID> editors = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            dependencies.add(new DesignDependency(new DesignId("a:" + "d".repeat(90) + String.format(Locale.ROOT, "%03d", i)),
                    "999999.999999.999999", "0".repeat(64)));
            editors.add(new UUID(0, i + 2));
        }
        var metadata = new DesignMetadata(new DesignId("test:large"), 1, "1.0.0", OWNER, "s".repeat(512),
                dependencies, "", new DesignPermissions(true, true, editors));
        List<Program.Node> nodes = new ArrayList<>();
        List<Program.Edge> edges = new ArrayList<>();
        String first = "b".repeat(64);
        nodes.add(new Program.Node(first, Program.Operation.CONSTANT, Program.ValueType.NONE,
                Program.ValueType.BOOLEAN, Map.of("value", "true")));
        for (int i = 1; i < count; i++) {
            String id = "n".repeat(61) + String.format(Locale.ROOT, "%03d", i);
            nodes.add(new Program.Node(id, Program.Operation.VECTOR_SELECT, Program.ValueType.BOOLEAN, Program.ValueType.VECTOR,
                    Map.of("true_dx", ONE, "true_dy", "0".repeat(128), "false_dx", "0".repeat(128), "false_dy", ONE)));
            edges.add(new Program.Edge(first, id));
        }
        int extraBytes = signedBytes - bytes(codec.writeEdited(new Program(metadata, nodes, edges, 256), OWNER));
        assertTrue(extraBytes > 0);
        for (int i = 1; i < nodes.size() && extraBytes > 0; i++) {
            Program.Node previous = nodes.get(i);
            Map<String, String> parameters = new TreeMap<>(previous.parameters());
            for (String key : List.copyOf(parameters.keySet())) {
                char[] value = parameters.get(key).toCharArray();
                for (int j = 0; j < value.length && extraBytes > 0; j++) {
                    if (value[j] == '0') { value[j] = '\u0660'; extraBytes--; }
                }
                parameters.put(key, new String(value));
            }
            nodes.set(i, new Program.Node(previous.id(), previous.operation(), previous.inputType(), previous.outputType(), parameters));
        }
        assertEquals(0, extraBytes);
        return new Program(metadata, nodes, edges, 256);
    }
}
