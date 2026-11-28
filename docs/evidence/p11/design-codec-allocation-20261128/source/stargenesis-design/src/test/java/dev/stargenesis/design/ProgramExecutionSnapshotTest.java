package dev.stargenesis.design;

import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgramExecutionSnapshotTest {
    private static final AgentId ACTOR = new AgentId(new UUID(0, 1));

    @Test
    void repeatedReadsAndBreakpointChangesReuseTheCurrentImmutableResult() {
        var session = session(List.of(waitNode("a"), waitNode("b")), List.of(), 2);
        var initial = session.result();
        assertSame(initial, session.result());
        session.addBreakpoint("a");
        assertEquals("BREAKPOINT", session.continueUntilPause().status());
        assertSame(initial, session.result());
        session.removeBreakpoint("a");
        session.addBreakpoint("b");
        session.stepInstruction();
        var first = session.result();
        assertNotSame(initial, first);
        assertEquals(1, first.instructionsExecuted());
        assertEquals("BREAKPOINT", session.continueUntilPause().status());
        assertSame(first, session.result());
        session.continueUntilPause();
        var completed = session.result();
        assertEquals("COMPLETED", completed.status());
        assertEquals(2, completed.commands().size());
        assertTrue(initial.trace().isEmpty());
        assertEquals(1, first.trace().size());
        assertEquals(1, first.commands().size());
        assertThrows(UnsupportedOperationException.class, () -> first.commands().clear());
        assertThrows(UnsupportedOperationException.class, () -> first.trace().clear());
        session.stepInstruction();
        session.continueUntilPause();
        assertSame(completed, session.result());
    }

    @Test
    void arithmeticFailureReplacesTheResultAndClearsOnlyCurrentPendingCommands() {
        var session = session(List.of(waitNode("a"), number("b", Long.MIN_VALUE),
                node("c", Program.Operation.NEGATE, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of())),
                List.of(new Program.Edge("b", "c")), 3);
        session.addBreakpoint("c");
        assertEquals("BREAKPOINT", session.continueUntilPause().status());
        var pending = session.result();
        assertEquals(1, pending.commands().size());
        assertEquals(2, pending.instructionsExecuted());
        session.stepInstruction();
        var failed = session.result();
        assertNotSame(pending, failed);
        assertEquals("ARITHMETIC_ERROR", failed.status());
        assertTrue(failed.commands().isEmpty());
        assertEquals(3, failed.trace().size());
        assertEquals(2, failed.instructionsExecuted());
        assertEquals(1, pending.commands().size());
        assertEquals(2, pending.trace().size());
        session.continueUntilPause();
        assertSame(failed, session.result());
    }

    @Test
    void budgetFailureReplacesTheResultAfterPausingAtTheNextBreakpoint() {
        var session = session(List.of(waitNode("a"), waitNode("b")), List.of(), 1);
        session.addBreakpoint("b");
        assertEquals("BREAKPOINT", session.continueUntilPause().status());
        var pending = session.result();
        assertFalse(pending.complete());
        assertEquals(1, pending.commands().size());
        session.continueUntilPause();
        var failed = session.result();
        assertEquals("INSTRUCTION_BUDGET_EXHAUSTED", failed.status());
        assertTrue(failed.complete());
        assertTrue(failed.commands().isEmpty());
        assertEquals(1, failed.instructionsExecuted());
        assertEquals(1, pending.commands().size());
        assertSame(failed, session.result());
    }

    @Test
    void dependencyIndexesPreserveOrderedOperandsAndFanOutAfterSourceReordering() {
        var session = session(List.of(
                node("difference", Program.Operation.SUBTRACT, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()),
                number("z_left", 19), number("a_right", 6),
                node("negative", Program.Operation.NEGATE, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()),
                node("sum", Program.Operation.ADD, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of())),
                List.of(new Program.Edge("z_left", "difference"), new Program.Edge("a_right", "difference"),
                        new Program.Edge("difference", "negative"), new Program.Edge("difference", "sum"),
                        new Program.Edge("a_right", "sum")), 5);
        session.continueUntilPause();
        var result = session.result();
        assertEquals("COMPLETED", result.status());
        assertEquals(List.of("IntegerValue[value=6]", "IntegerValue[value=19]", "IntegerValue[value=13]",
                "IntegerValue[value=-13]", "IntegerValue[value=19]"), result.trace().stream().map(ProgramDebugEvent::output).toList());
    }

    @Test
    void independentSessionsKeepSeparateValuesAndExecutionSnapshots() {
        var program = program(List.of(number("a", 7),
                node("b", Program.Operation.NEGATE, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of())),
                List.of(new Program.Edge("a", "b")), 2);
        var typed = new ProgramCompiler().compile(program);
        var first = new ProgramExecutionSession(typed, world(), ACTOR);
        var second = new ProgramExecutionSession(typed, world(), ACTOR);
        var initial = second.result();
        first.continueUntilPause();
        assertSame(initial, second.result());
        assertFalse(initial.complete());
        second.stepInstruction();
        assertEquals(1, second.result().instructionsExecuted());
        second.continueUntilPause();
        assertEquals(first.result(), second.result());
        assertNotSame(first.result(), second.result());
    }

    private static ProgramExecutionSession session(List<Program.Node> nodes, List<Program.Edge> edges, int budget) {
        return new ProgramExecutionSession(new ProgramCompiler().compile(program(nodes, edges, budget)), world(), ACTOR);
    }
    private static Program program(List<Program.Node> nodes, List<Program.Edge> edges, int budget) {
        var metadata = new DesignMetadata(new DesignId("test:execution-snapshot"), 1, "1.0.0", ACTOR.value(), "test",
                List.of(), "", new DesignPermissions(false, false, Set.of()));
        return new Program(metadata, nodes, edges, budget);
    }
    private static ProgramWorldView world() {
        return new ProgramWorldView(1, 1, 0, 0, List.of(new ProgramWorldView.Cell(0, 0, false, 0)),
                Map.of(ACTOR, new ProgramWorldView.Agent(ACTOR, 0, 0, 0)));
    }
    private static Program.Node number(String id, long value) {
        return node(id, Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", Long.toString(value)));
    }
    private static Program.Node waitNode(String id) {
        return node(id, Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of());
    }
    private static Program.Node node(String id, Program.Operation operation, Program.ValueType in, Program.ValueType out, Map<String, String> parameters) {
        return new Program.Node(id, operation, in, out, parameters);
    }
}
