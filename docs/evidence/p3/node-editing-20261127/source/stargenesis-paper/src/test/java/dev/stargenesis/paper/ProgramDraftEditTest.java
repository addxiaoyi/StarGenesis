package dev.stargenesis.paper;

import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgramDraftEditTest {
    @Test
    void commandAppliesVectorFieldsTogetherAndPreservesTypedGraphValidation() {
        ProgramEditorSession session = ProgramEditorSession.create(new UUID(0, 1));
        String vector = session.append(Program.Operation.VECTOR, List.of()).id();
        ProgramDraftEdit.parse(new String[]{"program", "params", vector, "dx=1", "dy=0"}).apply(session);
        assertEquals(Map.of("dx", "1", "dy", "0"), session.draft().nodes().getLast().parameters());
        var before = session.draft();
        assertThrows(IllegalArgumentException.class, () -> ProgramDraftEdit.parse(
                new String[]{"program", "params", vector, "dx=1", "dy=1"}).apply(session));
        assertEquals(before, session.draft());
    }

    @Test
    void duplicateMalformedUnboundedAndUnknownCommandsAreRejected() {
        for (String[] args : List.of(new String[]{"program", "params", "n"},
                new String[]{"program", "params", "n", "value=1", "value=2"},
                new String[]{"program", "params", "n", "value="},
                new String[]{"program", "params", "n", "=1"},
                new String[]{"program", "params", "n", "value"},
                new String[]{"program", "inputs", "n", "a", "b", "c"},
                new String[]{"program", "unknown", "n"}))
            assertThrows(IllegalArgumentException.class, () -> ProgramDraftEdit.parse(args));
        String[] tooMany = new String[20]; java.util.Arrays.fill(tooMany, "value=1");
        tooMany[1] = "params";
        assertThrows(IllegalArgumentException.class, () -> ProgramDraftEdit.parse(tooMany));
    }

    @Test
    void inputCommandKeepsExplicitOperandOrderAndUsesSemanticChecks() {
        var edit = ProgramDraftEdit.parse(new String[]{"program", "inputs", "difference", "right", "left"});
        assertEquals(List.of("right", "left"), edit.inputs());
        assertThrows(UnsupportedOperationException.class, () -> edit.inputs().add("extra"));
        ProgramEditorSession session = ProgramEditorSession.create(new UUID(0, 1));
        assertThrows(IllegalArgumentException.class, () -> ProgramDraftEdit.parse(
                new String[]{"program", "inputs", "harvest"}).apply(session));
        assertDoesNotThrow(() -> ProgramDraftEdit.parse(new String[]{"program", "inputs", "sense_resource"}).apply(session));
    }
}
