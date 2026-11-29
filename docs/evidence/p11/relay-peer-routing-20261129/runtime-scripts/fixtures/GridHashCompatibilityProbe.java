package dev.stargenesis.sim;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.StepInput;
import dev.stargenesis.api.sim.StepResult;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Hashes all checkpoints and complete step outputs using the same scenarios against old/new plugin JARs. */
public final class GridHashCompatibilityProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("OUTPUT_DIRECTORY");
        Path directory = Path.of(args[0]); Files.createDirectories(directory);
        for (int size : List.of(1, 16, 64)) {
            int count = size == 1 ? 1 : size == 16 ? 16 : 256;
            List<GridAgentStart> starts = new ArrayList<>();
            for (int i = 0; i < count; i++) starts.add(new GridAgentStart(
                    new AgentId(new UUID((i % 2 == 0 ? Long.MIN_VALUE : 0) + i, Long.MAX_VALUE - i)), i % size, i / size));
            Collections.reverse(starts);
            GridWorldSettings settings = new GridWorldSettings("hash-compatibility-" + size, Long.MIN_VALUE + 93,
                    size, size, 37, new SimulationBudget(129, 256, 17, 64, 33, 513), starts);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes); GridSimulationWorld world = new GridSimulationWorld(settings)) {
                checkpoint(output, world);
                System.out.printf("{\"size\":%d,\"agents\":%d,\"initial_hash\":\"%s\"}%n", size, count, world.stateHash());
                GridSimulationWorld restored = null;
                try {
                    for (int tick = 0; tick < 64; tick++) {
                        if (tick == 32) restored = GridSimulationWorld.restore(world.checkpoint());
                        StepInput input = input(world.tick(), starts);
                        StepResult result = world.step(input);
                        if (restored != null && (!result.equals(restored.step(input))
                                || !world.snapshot().equals(restored.snapshot()))) throw new AssertionError("Restore diverged");
                        output.writeLong(result.tick()); output.writeUTF(result.stateHash());
                        output.writeBoolean(result.terminal()); output.writeUTF(result.reason());
                        output.writeInt(result.events().size());
                        for (var event : result.events()) {
                            output.writeUTF(event.evidenceId().toString()); output.writeUTF(event.type());
                            output.writeInt(event.data().size());
                            for (var entry : new TreeMap<>(event.data()).entrySet()) {
                                output.writeUTF(entry.getKey()); output.writeUTF(entry.getValue());
                            }
                        }
                        checkpoint(output, world);
                    }
                } finally { if (restored != null) restored.close(); }
                try (GridSimulationWorld replayed = GridSimulationWorld.replay(world.replayLog())) {
                    if (!world.snapshot().equals(replayed.snapshot())) throw new AssertionError("Replay diverged");
                }
                System.out.printf("{\"size\":%d,\"final_hash\":\"%s\",\"transcript_sha256\":\"%s\"}%n",
                        size, world.stateHash(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())));
            }
            Files.write(directory.resolve("grid-" + size + ".transcript"), bytes.toByteArray());
        }
    }

    private static StepInput input(long tick, List<GridAgentStart> starts) {
        if (tick % 8 == 7) return new StepInput(tick, List.of());
        String action = switch ((int) (tick % 8)) {
            case 0 -> "gather";
            case 1 -> "deposit";
            case 2, 3 -> "move";
            case 4 -> "unknown_action";
            default -> "wait";
        };
        Map<String, Long> arguments = switch ((int) (tick % 8)) {
            case 1 -> Map.of("amount", 1L);
            case 2 -> Map.of("dx", 1L, "dy", 0L);
            case 3 -> Map.of("dx", 0L, "dy", 1L);
            case 6 -> Map.of("invalid", Long.MIN_VALUE);
            default -> Map.of();
        };
        return new StepInput(tick, starts.stream().map(start -> new StepInput.Command(start.id(), tick, action, arguments)).toList());
    }

    private static void checkpoint(DataOutputStream output, GridSimulationWorld world) throws Exception {
        byte[] encoded = GridWorldCheckpointCodec.encode(world.checkpoint());
        output.writeInt(encoded.length); output.write(encoded);
        if (!world.stateHash().equals(world.snapshot().stateHash())) throw new AssertionError("Query diverged");
    }
}
