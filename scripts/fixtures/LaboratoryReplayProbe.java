package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Program;
import dev.stargenesis.design.ProgramEditorSession;
import dev.stargenesis.sim.GridSimulationWorld;
import dev.stargenesis.sim.GridWorldCheckpoint;
import dev.stargenesis.sim.GridWorldReplayCheckpoint;
import dev.stargenesis.sim.GridWorldReplayCheckpointCodec;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Identical bytes and probe for old/new artifacts; excludes disk IO, networking and server scheduling. */
public final class LaboratoryReplayProbe {
    private static final UUID OWNER = new UUID(0, 123);
    private static final SimulationBudget BUDGET = new SimulationBudget(128, 16, 8, 5000, 16, 64);
    private static volatile Object sink;

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("prepare")) {
            prepare(Path.of(args[1]));
            return;
        }
        if (args.length != 4) throw new IllegalArgumentException("<checkpoint> <warmup> <iterations> <rounds>");
        byte[] encoded = Files.readAllBytes(Path.of(args[0]));
        GridWorldReplayCheckpoint replay = GridWorldReplayCheckpointCodec.decode(encoded);
        LaboratorySession session = resume(encoded);
        if (!session.snapshot().equals(replay.current().snapshot())) throw new AssertionError("Snapshot mismatch");
        ProgramEditorSession editor = ProgramEditorSession.create(OWNER);
        editor.preview();
        Program program = (Program) new DesignCodec().load(editor.save(new DesignCodec()));
        int warmup = positive(args[1]), iterations = positive(args[2]), rounds = positive(args[3]);
        ThreadMXBean memory = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter required");
        memory.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        System.out.printf(Locale.ROOT,
                "{\"java\":\"%s\",\"checkpoint_sha256\":\"%s\",\"frames\":%d,\"commands\":%d,"
                + "\"state_hash\":\"%s\",\"warmup\":%d,\"iterations\":%d,\"rounds\":%d}%n",
                System.getProperty("java.version"), sha(encoded), replay.inputs().size(),
                replay.inputs().stream().mapToInt(input -> input.commands().size()).sum(),
                session.snapshot().stateHash(), warmup, iterations, rounds);
        for (String operation : List.of("resume", "snapshot", "debug")) {
            int multiplier = operation.equals("snapshot") ? 100 : 1;
            int count = iterations * multiplier;
            for (int i = 0; i < warmup * multiplier; i++) consume(operation, encoded, session, program);
            for (int round = 0; round < rounds; round++) {
                long allocation = memory.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                for (int i = 0; i < count; i++) consume(operation, encoded, session, program);
                long elapsed = System.nanoTime() - start;
                long allocated = memory.getThreadAllocatedBytes(thread) - allocation;
                System.out.printf(Locale.ROOT,
                        "{\"operation\":\"%s\",\"round\":%d,\"iterations\":%d,\"ns_per_op\":%.3f,\"bytes_per_op\":%.3f}%n",
                        operation, round, count, (double) elapsed / count, (double) allocated / count);
            }
        }
        ProgramDebugSession debug = session.debug(program);
        debug.continueExecution();
        if (!debug.canApply() || !debug.snapshot().equals(replay.current().snapshot()))
            throw new AssertionError("Preview did not complete against the input state");
        if (!Arrays.equals(encoded, session.encodeCheckpoint()) || !Arrays.equals(encoded, resume(encoded).encodeCheckpoint()))
            throw new AssertionError("Read or preview changed replay bytes");
    }

    private static void consume(String operation, byte[] bytes, LaboratorySession session, Program program) {
        sink = switch (operation) {
            case "resume" -> resume(bytes);
            case "snapshot" -> session.snapshot();
            case "debug" -> session.debug(program);
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static LaboratorySession resume(byte[] encoded) { return LaboratorySession.resume(OWNER, encoded, BUDGET, 100); }

    private static int positive(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > 1000) throw new IllegalArgumentException("Iteration count outside bounds");
        return parsed;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void prepare(Path directory) throws Exception {
        Files.createDirectories(directory);
        byte[] idle = LaboratorySession.start(OWNER, BUDGET, 100).encodeCheckpoint();
        Files.write(directory.resolve("idle.checkpoint"), idle);
        GridWorldCheckpoint baseline = GridWorldReplayCheckpointCodec.decode(idle).baseline();
        List<StepInput> inputs = new ArrayList<>();
        try (GridSimulationWorld world = GridSimulationWorld.restore(baseline)) {
            for (int i = 0; i < GridWorldReplayCheckpoint.MAX_REPLAY_COMMANDS; i++) {
                String action = i == 0 ? "gather" : i == 1 ? "deposit" : "wait";
                StepInput input = new StepInput(world.tick(), List.of(new StepInput.Command(new AgentId(OWNER), 0,
                        action, i == 1 ? Map.of("amount", 1L) : Map.of())));
                world.step(input);
                inputs.add(input);
            }
            Files.write(directory.resolve("history.checkpoint"), GridWorldReplayCheckpointCodec.encode(
                    new GridWorldReplayCheckpoint(baseline, world.checkpoint(), inputs)));
        }
    }
}
