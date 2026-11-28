package dev.stargenesis.paper;

import dev.stargenesis.sim.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Identical input generation and recovery checks for old/new plugin JARs and private runtime fixtures. */
public final class EcologyEditingProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !(args[0].equals("prepare") || args[0].equals("verify")))
            throw new IllegalArgumentException("prepare|verify OWNER_UUID PEER_UUID DIRECTORY");
        UUID owner = UUID.fromString(args[1]), peer = UUID.fromString(args[2]);
        Path directory = Path.of(args[3]); Files.createDirectories(directory);
        if (args[0].equals("prepare")) {
            try (var world = EcologyWorld.restore(EcologyCheckpointCodec.decode(
                    EcologySession.start(owner).encodeCheckpoint(owner)))) {
                for (int i = 0; i < 40; i++) world.editGenome(0, 2, -1);
                for (int i = 0; i < 6; i++) world.step();
                Files.write(directory.resolve("aged.checkpoint"), EcologyCheckpointCodec.encode(world.checkpoint()));
            }
            var settings = EcologySession.start(peer).settings(peer).withReactionNetwork(List.of(), List.of(), Map.of());
            try (var world = new EcologyWorld(settings)) {
                for (int i = 48; i < 3001; i++) world.editGenome(0, 2, 1);
                for (int i = 4; i < 3000; i++) world.editGenome(0, 3, 1);
                for (int i = 0; i < 3000; i++) world.step();
                Files.write(directory.resolve("terminal-legacy.checkpoint"), EcologyCheckpointCodec.encode(world.checkpoint()));
            }
            return;
        }
        var aged = EcologyCheckpointCodec.decode(Files.readAllBytes(directory.resolve("aged.checkpoint")));
        try (var world = EcologyWorld.restore(aged)) {
            world.editGenome(0, 2, -1);
            byte[] boundary = EcologyCheckpointCodec.encode(world.checkpoint());
            Files.write(directory.resolve("boundary.checkpoint"), boundary);
            world.editGenome(0, 2, -1);
            try {
                byte[] repeated = EcologyCheckpointCodec.encode(world.checkpoint());
                if (!Arrays.equals(boundary, repeated)) throw new AssertionError("Boundary changes the saved state");
                Files.write(directory.resolve("repeated.checkpoint"), repeated);
                System.out.println("{\"lifespan_boundary_recoverable\":true}");
            } catch (IllegalArgumentException failure) {
                System.out.println("{\"lifespan_boundary_recoverable\":false,\"reason\":\"" + failure.getMessage() + "\"}");
            }
        }
        var legacy = Files.readAllBytes(directory.resolve("terminal-legacy.checkpoint"));
        try {
            var migrated = EcologySession.resume(peer, legacy);
            byte[] bytes = migrated.encodeCheckpoint(peer);
            if (!Arrays.equals(bytes, EcologySession.resume(peer, bytes).encodeCheckpoint(peer)))
                throw new AssertionError("Repeated migration changed bytes");
            Files.write(directory.resolve("terminal-migrated.checkpoint"), bytes);
            System.out.println("{\"terminal_catalog_migrated\":true}");
        } catch (IllegalStateException failure) {
            System.out.println("{\"terminal_catalog_migrated\":false,\"reason\":\"" + failure.getMessage() + "\"}");
        }
    }
}
