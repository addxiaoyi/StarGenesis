package dev.stargenesis.paper;

import dev.stargenesis.design.ProgramDebugEvent;
import dev.stargenesis.design.ProgramExecutionResult;
import dev.stargenesis.design.ProgramExecutionSession;
import dev.stargenesis.design.TypedProgram;
import dev.stargenesis.sim.GridWorldSnapshot;

import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** One bounded preview, owned by a player's current inventory and never persisted as executable state. */
final class ProgramDebugSession {
    private final UUID owner;
    private final String programHash;
    private final byte[] baseline;
    private final GridWorldSnapshot snapshot;
    private final TypedProgram program;
    private final ProgramExecutionSession execution;
    private final Set<String> breakpoints = new TreeSet<>();
    private ProgramDebugEvent lastEvent;
    private boolean applied;

    ProgramDebugSession(UUID owner, String programHash, byte[] baseline, GridWorldSnapshot snapshot,
                        TypedProgram program, ProgramExecutionSession execution) {
        this.owner = owner;
        this.programHash = programHash;
        this.baseline = baseline.clone();
        this.snapshot = snapshot;
        this.program = program;
        this.execution = execution;
    }

    TypedProgram program() { return program; }
    String programHash() { return programHash; }
    GridWorldSnapshot snapshot() { return snapshot; }
    ProgramExecutionResult result() { return execution.result(); }
    ProgramDebugEvent lastEvent() { return lastEvent; }
    Set<String> breakpoints() { return Set.copyOf(breakpoints); }
    boolean applied() { return applied; }
    boolean canApply() { return !applied && execution.complete() && result().status().equals("COMPLETED"); }

    boolean step() {
        requireUnapplied();
        if (execution.complete()) return false;
        lastEvent = execution.stepInstruction();
        return true;
    }

    boolean continueExecution() {
        requireUnapplied();
        if (execution.complete()) return false;
        lastEvent = execution.continueUntilPause();
        return true;
    }

    void toggleBreakpoint(String node) {
        requireUnapplied();
        if (breakpoints.contains(node)) {
            execution.removeBreakpoint(node);
            breakpoints.remove(node);
        } else {
            execution.addBreakpoint(node);
            breakpoints.add(node);
        }
    }

    boolean clearBreakpoints() {
        requireUnapplied();
        if (breakpoints.isEmpty()) return false;
        breakpoints.forEach(execution::removeBreakpoint);
        breakpoints.clear();
        return true;
    }

    void requireApplicable(UUID actor, byte[] current) {
        prepareApplication(actor).requireApplicable(actor, current);
    }

    /** Capture on the player thread. Background commits never access this mutable debugger. */
    Application prepareApplication(UUID actor) {
        if (!owner.equals(actor)) throw new SecurityException("调试预览属于另一位玩家。");
        requireUnapplied();
        if (!canApply()) throw new IllegalStateException("请先成功运行完整行为图，再应用动作。");
        return new Application(owner, baseline, result());
    }

    void markApplied() { applied = true; }

    private void requireUnapplied() {
        if (applied) throw new IllegalStateException("调试结果已经应用，请重新打开调试器。");
    }

    static final class Application {
        private final UUID owner;
        private final byte[] baseline;
        private final ProgramExecutionResult result;

        private Application(UUID owner, byte[] baseline, ProgramExecutionResult result) {
            this.owner = owner;
            this.baseline = baseline;
            this.result = result;
        }

        void requireApplicable(UUID actor, byte[] current) {
            if (!owner.equals(actor)) throw new SecurityException("调试预览属于另一位玩家。");
            if (!Arrays.equals(baseline, current))
                throw new IllegalStateException("实验室状态已变化，请重新打开调试器。");
        }

        ProgramExecutionResult result() { return result; }
        int retainedBytes() { return baseline.length + dev.stargenesis.design.DesignCodec.MAX_DOCUMENT_BYTES; }
    }
}
