package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.sim.GridWorldReplayCheckpointCodec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProgramDebugSessionTest {
    private static final UUID OWNER = new UUID(0, 123);

    @Test
    void steppingAndBreakpointsUseOneSnapshotAndApplyExactlyTheNormalRun() {
        LaboratorySession lab = lab();
        byte[] before = lab.encodeCheckpoint();
        ProgramDebugSession debug = lab.debug(harvest());
        debug.toggleBreakpoint("harvest");
        debug.continueExecution();
        assertEquals("BREAKPOINT", debug.lastEvent().status());
        assertEquals(1, debug.result().instructionsExecuted());
        assertArrayEquals(before, lab.encodeCheckpoint());
        assertTrue(debug.result().commands().isEmpty());
        debug.step();
        assertEquals("gather", debug.result().commands().getFirst().action());
        assertTrue(debug.canApply());
        assertArrayEquals(before, lab.encodeCheckpoint());
        AtomicReference<byte[]> durable = new AtomicReference<>();
        lab.apply(debug, durable::set);
        LaboratorySession normal = lab(); normal.run(harvest());
        assertArrayEquals(normal.encodeCheckpoint(), durable.get());
        assertArrayEquals(durable.get(), lab.encodeCheckpoint());
        assertTrue(debug.applied());
        assertEquals(1, GridWorldReplayCheckpointCodec.decode(durable.get()).inputs().size());
        assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> fail("duplicate write")));
        assertThrows(IllegalStateException.class, debug::step);
    }

    @Test
    void unfinishedPreviewAndForeignActorNeverReachPersistence() {
        LaboratorySession lab = lab();
        ProgramDebugSession debug = lab.debug(harvest());
        assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> fail("unfinished write")));
        debug.continueExecution();
        LaboratorySession other = LaboratorySession.start(new UUID(0, 124), SimulationBudget.defaults(), 100);
        byte[] before = other.encodeCheckpoint();
        assertThrows(SecurityException.class, () -> other.apply(debug, bytes -> fail("foreign write")));
        assertArrayEquals(before, other.encodeCheckpoint());
        assertFalse(debug.applied());
    }

    @Test
    void changedLaboratoryRejectsCompletedPreviewWithoutLosingCurrentState() {
        LaboratorySession lab = lab();
        ProgramDebugSession debug = lab.debug(harvest());
        lab.act("wait", Map.of());
        byte[] current = lab.encodeCheckpoint();
        debug.continueExecution();
        assertEquals(0, debug.snapshot().tick());
        assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> fail("stale write")));
        assertArrayEquals(current, lab.encodeCheckpoint());
    }

    @Test
    void failedWriteLeavesPreviewRetryableAndWorldUnchanged() {
        LaboratorySession lab = lab();
        ProgramDebugSession debug = lab.debug(harvest()); debug.continueExecution();
        byte[] before = lab.encodeCheckpoint();
        assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> { throw new IllegalStateException("disk"); }));
        assertArrayEquals(before, lab.encodeCheckpoint());
        assertTrue(debug.canApply());
        AtomicInteger writes = new AtomicInteger();
        lab.apply(debug, bytes -> writes.incrementAndGet());
        assertEquals(1, writes.get());
        assertEquals(1, lab.snapshot().tick());
        assertEquals(lab.snapshot(), LaboratorySession.resume(OWNER, lab.encodeCheckpoint(), SimulationBudget.defaults(), 100).snapshot());
    }

    @Test
    void capturedApplicationDoesNotMutateDebuggerAndCannotCommitTwice() {
        LaboratorySession lab = lab();
        ProgramDebugSession debug = lab.debug(harvest()); debug.continueExecution();
        var application = debug.prepareApplication(OWNER);
        debug.toggleBreakpoint("harvest");
        assertThrows(UnsupportedOperationException.class, () -> application.result().commands().clear());
        AtomicInteger writes = new AtomicInteger();
        lab.apply(application, bytes -> writes.incrementAndGet());
        assertFalse(debug.applied(), "Only the player callback may mark the debugger applied");
        assertEquals(1, lab.snapshot().tick());
        assertThrows(IllegalStateException.class, () -> lab.apply(application, bytes -> fail("duplicate write")));
        assertEquals(1, writes.get());
        debug.markApplied();
        assertThrows(IllegalStateException.class, () -> debug.prepareApplication(OWNER));
    }

    @Test
    void ambiguousWriteCannotReapplyAgainstRecoveredCommittedReplay() {
        LaboratorySession lab = lab();
        ProgramDebugSession debug = lab.debug(harvest()); debug.continueExecution();
        AtomicReference<byte[]> durable = new AtomicReference<>();
        assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> {
            durable.set(bytes); throw new IllegalStateException("reply lost after commit");
        }));
        LaboratorySession recovered = LaboratorySession.resume(OWNER, durable.get(), SimulationBudget.defaults(), 100);
        assertThrows(IllegalStateException.class, () -> recovered.apply(debug, bytes -> fail("duplicate commit")));
        assertEquals(1, recovered.snapshot().tick());
    }

    @Test
    void executionFailureAndBudgetFailureDiscardEarlierActionsWithoutSaving() {
        List<Program.Node> nodes = List.of(
                node("a", Program.Operation.WAIT, Program.ValueType.NONE, Program.ValueType.NONE, Map.of()),
                node("b", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "1")),
                node("c", Program.Operation.CONSTANT, Program.ValueType.NONE, Program.ValueType.INTEGER, Map.of("value", "0")),
                node("d", Program.Operation.DIVIDE, Program.ValueType.INTEGER, Program.ValueType.INTEGER, Map.of()));
        for (int budget : List.of(1, 8)) {
            LaboratorySession lab = lab();
            byte[] before = lab.encodeCheckpoint();
            ProgramDebugSession debug = lab.debug(seal(nodes, List.of(new Program.Edge("b", "d"), new Program.Edge("c", "d")), budget));
            debug.step(); assertEquals(1, debug.result().commands().size());
            debug.continueExecution();
            assertEquals(budget == 1 ? "INSTRUCTION_BUDGET_EXHAUSTED" : "ARITHMETIC_ERROR", debug.result().status());
            assertTrue(debug.result().commands().isEmpty());
            assertThrows(IllegalStateException.class, () -> lab.apply(debug, bytes -> fail("failed execution saved")));
            assertArrayEquals(before, lab.encodeCheckpoint());
        }
    }

    @Test
    void previewRetainsProgramAuthorizationHashAndInstructionLimits() {
        LaboratorySession lab = lab();
        ProgramEditorSession foreign = ProgramEditorSession.create(new UUID(0, 124)); foreign.preview();
        Program privateProgram = (Program) new DesignCodec().load(foreign.save(new DesignCodec()));
        assertThrows(SecurityException.class, () -> lab.debug(privateProgram));
        Program valid = harvest();
        Program tampered = new Program(valid.metadata(), List.of(node("changed", Program.Operation.WAIT,
                Program.ValueType.NONE, Program.ValueType.NONE, Map.of())), List.of(), 64);
        assertThrows(IllegalArgumentException.class, () -> lab.debug(tampered));
        assertThrows(IllegalArgumentException.class, () -> lab.debug(seal(valid.nodes(), valid.edges(), 129)));
        LaboratorySession terminal = LaboratorySession.start(OWNER, new SimulationBudget(128, 16, 8, 1, 16, 64), 100);
        terminal.act("wait", Map.of());
        assertThrows(IllegalStateException.class, () -> terminal.debug(valid));
    }

    @Test
    void breakpointContinueAndCompletionDoNotAccumulateTraceOnRepeatedClicks() {
        ProgramDebugSession debug = lab().debug(harvest());
        debug.toggleBreakpoint("sense_resource"); debug.continueExecution();
        assertEquals(0, debug.result().instructionsExecuted());
        assertThrows(IllegalArgumentException.class, () -> debug.toggleBreakpoint("missing"));
        assertEquals(Set.of("sense_resource"), debug.breakpoints());
        debug.continueExecution(); assertTrue(debug.canApply());
        var completed = debug.result();
        for (int i = 0; i < 1_000; i++) { debug.continueExecution(); debug.step(); }
        assertEquals(completed, debug.result());
        debug.clearBreakpoints(); assertTrue(debug.breakpoints().isEmpty());
    }

    private static LaboratorySession lab() { return LaboratorySession.start(OWNER, SimulationBudget.defaults(), 100); }
    private static Program harvest() {
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER); editor.preview();
        return (Program) new DesignCodec().load(editor.save(new DesignCodec()));
    }
    private static Program.Node node(String id, Program.Operation op, Program.ValueType input, Program.ValueType output,
                                     Map<String, String> params) { return new Program.Node(id, op, input, output, params); }
    private static Program seal(List<Program.Node> nodes, List<Program.Edge> edges, int budget) {
        var metadata = new DesignMetadata(new DesignId("genesis:debug-test"), 1, "1.0.0", OWNER, "test",
                List.of(), "0".repeat(64), new DesignPermissions(false, false, Set.of()));
        DesignCodec codec = new DesignCodec();
        return (Program) codec.load(codec.writeEdited(new Program(metadata, nodes, edges, budget), OWNER));
    }
}
