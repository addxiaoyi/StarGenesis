package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class ArenaStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    private static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (IOException | IllegalStateException failure) {
            System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName());
        }
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-arena-storage-access-");
        var rules = (ArenaRuleset) new DesignCodec().load(Files.readString(Path.of(args[0])));
        ArenaRoom room = new ArenaRoom(new UUID(0, 61), new UUID(0, 62), rules);
        ArenaRoomStore store = new ArenaRoomStore(data);
        store.save(room.checkpoint());
        Path file = data.resolve("arena-matches").resolve(room.id() + ".match");
        byte[] original = Files.readAllBytes(file);
        var gateway = new ArenaNetworkPolicy("hub_a", "hub_b");
        observe("readable_local_room_guard", () -> {
            gateway.requireStoredRoomsAllowed(store.loadAll().size()); return "ACCEPTED";
        });
        var mode = Files.getPosixFilePermissions(data);
        try {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rw-------"));
            if (Files.isReadable(file)) throw new IllegalStateException("Ineffective permission fault");
            System.out.println("parent_fault_effective=true");
            observe("load_under_parent_fault", () -> store.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("local_room_guard_under_parent_fault", () -> {
                gateway.requireStoredRoomsAllowed(store.loadAll().size()); return "FALSE_ACCEPTED";
            });
        } finally { Files.setPosixFilePermissions(data, mode); }
        System.out.println("checkpoint_preserved=" + Arrays.equals(original, Files.readAllBytes(file)));
        System.out.println("restored_after_repair=" + store.loadAll().equals(List.of(room.checkpoint())));
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
